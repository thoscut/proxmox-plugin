package org.jenkinsci.plugins.proxmox;

import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.labels.LabelAtom;
import hudson.slaves.Cloud;
import hudson.slaves.CloudRetentionStrategy;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.NodeProperty;
import hudson.slaves.RetentionStrategy;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;

import java.io.IOException;
import java.util.Collection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.security.auth.login.LoginException;
import jenkins.model.Jenkins;
import kong.unirest.json.JSONObject;

import org.jenkinsci.plugins.proxmox.pve2api.Connector;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.RelativePath;
import org.kohsuke.stapler.verb.POST;

public class ProxmoxCloudSlaveTemplate extends AbstractDescribableImpl<ProxmoxCloudSlaveTemplate> {

    private static final Logger LOGGER = Logger.getLogger(ProxmoxCloudSlaveTemplate.class.getName());

    // Synchronization map to prevent concurrent clone operations from the same template VM
    private static final ConcurrentHashMap<String, Object> CLONE_LOCKS = new ConcurrentHashMap<>();
    
    private final String templateName;
    private final String labels;
    private final String remoteFS;
    private final String numExecutors;
    private final String datacenterNode;
    private final String templateVmId;
    private final String snapshotName;
    private final int instanceCap;
    private final int maxIdleMinutes;
    private final int limitedBuildsBeforeDisconnect;
    private final boolean startVM;
    private final boolean linkedClone;
    private final int startupWaitingPeriodSeconds;
    private final ComputerLauncher launcher;
    private final RetentionStrategy<?> retentionStrategy;
    private final List<? extends NodeProperty<?>> nodeProperties;
    private final String postCloneCommand;
    private final int postCloneCommandTimeout;
    private final boolean runPostCloneCommand;
    private boolean waitForGuestAgent;
    private int waitForGuestAgentTimeoutSeconds;
    private final boolean forceCleanupRunningVMs;

    private transient Set<LabelAtom> labelSet;
    private transient AtomicInteger currentlyProvisioning = new AtomicInteger(0);

    @DataBoundConstructor
    public ProxmoxCloudSlaveTemplate(String templateName,
                                   String labels,
                                   String remoteFS,
                                   String numExecutors,
                                   String datacenterNode,
                                   String templateVmId,
                                   String snapshotName,
                                   int instanceCap,
                                   int maxIdleMinutes,
                                   int limitedBuildsBeforeDisconnect,
                                   boolean startVM,
                                   boolean linkedClone,
                                   int startupWaitingPeriodSeconds,
                                   ComputerLauncher launcher,
                                   RetentionStrategy<?> retentionStrategy,
                                   List<? extends NodeProperty<?>> nodeProperties,
                                   String postCloneCommand,
                                   int postCloneCommandTimeout,
                                   boolean runPostCloneCommand,
                                   boolean forceCleanupRunningVMs) {
        this.templateName = templateName;
        this.labels = labels;
        this.remoteFS = remoteFS;
        this.numExecutors = numExecutors;
        this.datacenterNode = datacenterNode;
        this.templateVmId = templateVmId;
        this.snapshotName = snapshotName;
        this.instanceCap = instanceCap;
        this.maxIdleMinutes = maxIdleMinutes;
        this.limitedBuildsBeforeDisconnect = limitedBuildsBeforeDisconnect;
        this.startVM = startVM;
        this.linkedClone = linkedClone;
        this.startupWaitingPeriodSeconds = startupWaitingPeriodSeconds;
        this.launcher = launcher;
        this.retentionStrategy = retentionStrategy;
        this.nodeProperties = nodeProperties;
        this.postCloneCommand = postCloneCommand;
        this.postCloneCommandTimeout = postCloneCommandTimeout > 0 ? postCloneCommandTimeout : 300;
        this.runPostCloneCommand = runPostCloneCommand;
        this.forceCleanupRunningVMs = forceCleanupRunningVMs;
        // Default values for new fields (will be set via setters or readResolve)
        this.waitForGuestAgent = false;
        this.waitForGuestAgentTimeoutSeconds = 120;
    }

    @DataBoundSetter
    public void setWaitForGuestAgent(boolean waitForGuestAgent) {
        this.waitForGuestAgent = waitForGuestAgent;
    }

    @DataBoundSetter
    public void setWaitForGuestAgentTimeoutSeconds(int waitForGuestAgentTimeoutSeconds) {
        this.waitForGuestAgentTimeoutSeconds = waitForGuestAgentTimeoutSeconds > 0 ? waitForGuestAgentTimeoutSeconds : 120;
    }

    /** @return whether the template's agents carry the label, which may be an expression such as {@code linux && docker} */
    public boolean canProvision(Label label) {
        return label == null || label.matches(getLabelAtoms());
    }

    private Set<LabelAtom> getLabelAtoms() {
        if (labelSet == null) {
            labelSet = Label.parse(labels);
        }
        return labelSet;
    }

    public ProvisionedVirtualMachineSlave provision(Datacenter datacenter) throws Exception {
        return provision(datacenter, null);
    }

    /**
     * Clones the template virtual machine, brings the clone up and returns the agent for it. If
     * anything fails after the clone was created, the clone is deleted again, so a failed attempt
     * leaves nothing behind in Proxmox.
     *
     * @param plannedNodeName the name of the agent and of the clone; generated if {@code null}
     */
    public ProvisionedVirtualMachineSlave provision(Datacenter datacenter, String plannedNodeName) throws Exception {
        if (templateVmId == null || templateVmId.trim().isEmpty()) {
            String errorMessage = "Template VM ID is not configured for template '" + templateName
                    + "'. Please configure the template in Jenkins cloud settings.";
            LOGGER.log(Level.SEVERE, errorMessage);
            throw new IllegalStateException(errorMessage);
        }

        Connector proxmoxApi = null;
        Integer clonedVmId = null;
        try {
            proxmoxApi = datacenter.proxmoxInstance();
            String cloneName = plannedNodeName != null ? plannedNodeName : newAgentName();
            clonedVmId = cloneVmFromTemplate(proxmoxApi, cloneName);

            if (startVM) {
                startClonedVm(proxmoxApi, clonedVmId, cloneName);
                if (waitForGuestAgent && !isPostCloneCommandConfigured()) {
                    waitForGuestAgentReady(proxmoxApi, clonedVmId, cloneName);
                }
            }

            if (isPostCloneCommandConfigured()) {
                executePostCloneCommand(proxmoxApi, clonedVmId, cloneName);
            }

            ProvisionedVirtualMachineSlave agent = new ProvisionedVirtualMachineSlave(
                    cloneName,
                    "Provisioned from the Proxmox template " + templateName,
                    remoteFS,
                    numExecutors,
                    Node.Mode.NORMAL,
                    labels,
                    launcher,
                    effectiveRetentionStrategy(),
                    nodeProperties,
                    datacenter.getDatacenterDescription(),
                    datacenterNode,
                    clonedVmId,
                    snapshotName,
                    startVM,
                    startupWaitingPeriodSeconds);
            agent.setTemplateName(templateName);
            if (limitedBuildsBeforeDisconnect > 0) {
                agent.setLimitedBuildsCount(limitedBuildsBeforeDisconnect);
            }
            return agent;
        } catch (Exception e) {
            if (clonedVmId != null) {
                deleteFailedClone(proxmoxApi, clonedVmId);
            }
            throw e;
        }
    }

    /**
     * The retention strategy of the agents. Without a selected strategy, agents are removed after
     * {@link #getMaxIdleMinutes()} idle minutes, so that clones do not run forever.
     */
    RetentionStrategy<?> effectiveRetentionStrategy() {
        if (retentionStrategy != null) {
            return retentionStrategy;
        }
        return new CloudRetentionStrategy(Math.max(1, maxIdleMinutes));
    }

    private boolean isPostCloneCommandConfigured() {
        return runPostCloneCommand && postCloneCommand != null && !postCloneCommand.trim().isEmpty();
    }

    /** Stops and deletes a clone whose provisioning failed; failures are only logged. */
    private void deleteFailedClone(Connector proxmoxApi, Integer vmId) {
        LOGGER.log(Level.INFO, "Provisioning from template {0} failed; deleting the clone {1}", new Object[] {
            templateName, String.valueOf(vmId)
        });
        try {
            if (proxmoxApi.isQemuMachineRunning(datacenterNode, vmId)) {
                String stopTask = proxmoxApi.stopQemuMachine(datacenterNode, vmId);
                proxmoxApi.waitForTaskToFinish(datacenterNode, stopTask);
            }
            proxmoxApi.deleteQemuMachine(datacenterNode, vmId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.log(Level.WARNING, "Interrupted while deleting the failed clone " + vmId, e);
        } catch (LoginException | IOException | RuntimeException e) {
            // The hourly cleanup finds the clone by its name and deletes it later.
            LOGGER.log(Level.WARNING, "Could not delete the failed clone " + vmId, e);
        }
    }

    // ------------------------------------------------------------------
    // Names of agents and clones
    // ------------------------------------------------------------------

    private static final AtomicLong LAST_NAME_STAMP = new AtomicLong();

    /**
     * @return a new name for an agent and its clone: {@code <template>-<jenkins id>-<stamp>}. The
     *     template part is a valid host name label, as Proxmox requires for the names of virtual
     *     machines; the Jenkins id lets the cleanup recognise the clones of this Jenkins; the stamp
     *     is unique even for names that are created in the same millisecond.
     */
    String newAgentName() {
        long now = System.currentTimeMillis();
        long stamp = LAST_NAME_STAMP.updateAndGet(last -> Math.max(last + 1, now));
        return clonePrefix(templateName, Datacenter.getJenkinsInstanceId()) + stamp;
    }

    /** @return the prefix of the names of all clones of a template that this Jenkins created */
    static String clonePrefix(String templateName, String jenkinsInstanceId) {
        return dnsLabel(templateName) + "-" + jenkinsInstanceId + "-";
    }

    /**
     * @return the text reduced to letters, digits and single dashes, so it can be part of a host
     *     name ("Ubuntu 22.04 Docker" becomes "Ubuntu-22-04-Docker")
     */
    static String dnsLabel(String text) {
        String label = text == null ? "" : text.replaceAll("[^A-Za-z0-9]+", "-");
        label = label.replaceAll("^-+|-+$", "");
        if (label.length() > 40) {
            label = label.substring(0, 40).replaceAll("-+$", "");
        }
        return label.isEmpty() ? "proxmox-agent" : label;
    }

    // ------------------------------------------------------------------
    // Capacity
    // ------------------------------------------------------------------

    /**
     * @return how many more agents the template's instance cap allows, {@code Integer.MAX_VALUE}
     *     if it has no cap (0)
     */
    int remainingCapacity() {
        if (instanceCap <= 0) {
            return Integer.MAX_VALUE;
        }
        return Math.max(0, instanceCap - getCurrentAgentCount());
    }

    /** Counts an agent that was planned for this template until {@link #release()} is called. */
    void reserve() {
        provisioningCounter().incrementAndGet();
    }

    /** Ends a {@link #reserve()} once the planned agent was provisioned or failed. */
    void release() {
        provisioningCounter().decrementAndGet();
    }

    private synchronized AtomicInteger provisioningCounter() {
        if (currentlyProvisioning == null) {
            currentlyProvisioning = new AtomicInteger(0);
        }
        return currentlyProvisioning;
    }

    /** @return whether the agent was provisioned from this template */
    boolean isTemplateOf(ProvisionedVirtualMachineSlave agent) {
        String name = agent.getTemplateName();
        if (name != null) {
            return templateName.equals(name);
        }
        // Agents of older versions were named "<template name>-<timestamp>".
        String nodeName = agent.getNodeName();
        int dashIndex = nodeName.lastIndexOf('-');
        return dashIndex > 0 && templateName.equals(nodeName.substring(0, dashIndex));
    }

    /** @return the agents of this template that exist, are planned or are being provisioned */
    private int getCurrentAgentCount() {
        int count = 0;
        for (Node node : Jenkins.get().getNodes()) {
            if (node instanceof ProvisionedVirtualMachineSlave && isTemplateOf((ProvisionedVirtualMachineSlave) node)) {
                count++;
            }
        }
        return count + provisioningCounter().get();
    }

    private Integer cloneVmFromTemplate(Connector proxmoxApi, String cloneName)
            throws LoginException, IOException {
        // Create a unique lock key based on datacenter node and template VM ID to prevent concurrent clones
        String lockKey = datacenterNode + ":" + templateVmId;
        Object lock = CLONE_LOCKS.computeIfAbsent(lockKey, k -> new Object());

        LOGGER.log(Level.INFO, "Acquiring clone lock for template VM {0} on node {1} (key: {2})",
                  new Object[]{templateVmId, datacenterNode, lockKey});

        synchronized (lock) {
            LOGGER.log(Level.INFO, "Clone lock acquired for template VM {0} on node {1}, starting clone operation",
                      new Object[]{templateVmId, datacenterNode});
            try {
                return performClone(proxmoxApi, cloneName, lockKey);
            } finally {
                LOGGER.log(Level.INFO, "Clone operation completed for template VM {0} on node {1}, releasing lock",
                          new Object[]{templateVmId, datacenterNode});
                // Clean up the lock if no other threads are waiting - this helps prevent memory leaks
                // We keep it simple and let the GC handle cleanup when the map grows too large
            }
        }
    }

    private Integer performClone(Connector proxmoxApi, String cloneName, String lockKey)
            throws LoginException, IOException {
        // Validate templateVmId is not empty
        if (templateVmId == null || templateVmId.trim().isEmpty()) {
            String errorMessage = "Template VM ID is not configured for template '" + templateName +
                                  "'. Please configure the template in Jenkins cloud settings.";
            LOGGER.log(Level.SEVERE, errorMessage);
            throw new IllegalStateException(errorMessage);
        }

        Integer templateVmIdInt = Integer.parseInt(templateVmId);
        
        // Get template name for better logging
        String templateVmName = proxmoxApi.getQemuMachines().get(templateVmIdInt);
        // Fallback if template name not found
        if (templateVmName == null) {
            templateVmName = "VM-" + templateVmIdInt;
        }
        
        // Determine the actual snapshot parameter to use first
        // This affects whether we can clone from a running VM
        String actualSnapshotParam = null;
        if (snapshotName != null && !snapshotName.isEmpty()) {
            if ("current".equals(snapshotName)) {
                // For "current", always clone from current state without snapshot parameter
                actualSnapshotParam = null;
                LOGGER.log(Level.FINE, "Cloning from current state of template VM {0} (ID: {1}) - no snapshot parameter used",
                          new Object[]{templateVmName, templateVmIdInt.toString()});
            } else {
                // Validate specific snapshot exists
                List<String> availableSnapshots = proxmoxApi.getQemuMachineSnapshots(datacenterNode, templateVmIdInt);
                if (!availableSnapshots.contains(snapshotName)) {
                    String errorMessage = "Snapshot '" + snapshotName + "' does not exist on template VM " + templateVmName + 
                                          " (ID: " + templateVmIdInt + "). Available snapshots: " + availableSnapshots + 
                                          " (Note: 'current' refers to the current state and is always available)";
                    LOGGER.log(Level.SEVERE, errorMessage);
                    throw new IllegalStateException(errorMessage);
                }
                actualSnapshotParam = snapshotName;
                LOGGER.log(Level.FINE, "Using snapshot '{0}' for template VM {1} (ID: {2})",
                          new Object[]{snapshotName, templateVmName, templateVmIdInt.toString()});
            }
        }

        // Check if template VM is running - only block if explicitly cloning from "current" state
        // Note: We allow cloning from running VMs when using a specific snapshot name
        boolean templateIsRunning = proxmoxApi.isQemuMachineRunning(datacenterNode, templateVmIdInt);
        boolean isCloningFromCurrentState = "current".equals(snapshotName) || (snapshotName == null || snapshotName.isEmpty());

        if (templateIsRunning && isCloningFromCurrentState && actualSnapshotParam == null) {
            String errorMessage = "Cannot clone from running template VM " + templateVmName + " (ID: " + templateVmIdInt +
                                  ") from current state. Template VM must be stopped before cloning from current state " +
                                  "to avoid data corruption. To clone from a running VM, select a specific snapshot instead.";
            LOGGER.log(Level.SEVERE, errorMessage);
            throw new IllegalStateException(errorMessage);
        }

        if (templateIsRunning) {
            if (actualSnapshotParam != null) {
                LOGGER.log(Level.INFO, "Template VM {0} (ID: {1}) is running, but cloning from snapshot '{2}' is safe",
                          new Object[]{templateVmName, templateVmIdInt.toString(), actualSnapshotParam});
            }
        } else {
            String stateInfo = actualSnapshotParam != null ? "from snapshot '" + actualSnapshotParam + "'" : "from current state";
            LOGGER.log(Level.FINE, "Template VM {0} (ID: {1}) is stopped, proceeding with clone operation {2}",
                      new Object[]{templateVmName, templateVmIdInt.toString(), stateInfo});
        }

        Integer nextVmId = getNextAvailableVmId(proxmoxApi);
        
        String taskStatus = null;
        boolean usedLinkedClone = false;
        
        // Try linked clone first if requested
        if (linkedClone) {
            try {
                taskStatus = proxmoxApi.cloneQemuMachine(datacenterNode, templateVmIdInt, nextVmId, cloneName, false, actualSnapshotParam);
                usedLinkedClone = true;
                String snapshotInfo = (actualSnapshotParam != null) ? " from snapshot '" + actualSnapshotParam + "'" : " from current state";
                LOGGER.log(Level.INFO, "Started linked clone task for VM {0} (ID: {1}) from template {2} (ID: {3}){4}: {5}",
                          new Object[]{cloneName, nextVmId.toString(), templateVmName, templateVmIdInt.toString(), snapshotInfo, taskStatus});
            } catch (IOException | RuntimeException e) {
                // Check if the error is due to linked clone not being supported
                if (e.getMessage() != null && e.getMessage().contains("Linked clone feature is not supported")) {
                    LOGGER.log(Level.WARNING, "Linked clone not supported for template {0} (ID: {1}), falling back to full clone: {2}",
                              new Object[]{templateVmName, templateVmIdInt.toString(), e.getMessage()});
                    // Will fall through to full clone attempt
                } else {
                    // Re-throw other types of runtime exceptions
                    throw e;
                }
            }
        }

        // If linked clone wasn't requested or failed, try full clone
        if (taskStatus == null) {
            taskStatus = proxmoxApi.cloneQemuMachine(datacenterNode, templateVmIdInt, nextVmId, cloneName, true, actualSnapshotParam);
            String snapshotInfo = (actualSnapshotParam != null) ? " from snapshot '" + actualSnapshotParam + "'" : " from current state";
            LOGGER.log(Level.INFO, "Started full clone task for VM {0} (ID: {1}) from template {2} (ID: {3}){4}: {5}",
                      new Object[]{cloneName, nextVmId.toString(), templateVmName, templateVmIdInt.toString(), snapshotInfo, taskStatus});
        }

        // Wait for clone task to complete before proceeding
        LOGGER.log(Level.INFO, "Waiting for clone task {0} to complete for VM {1}...",
                  new Object[]{taskStatus, cloneName});
        try {
            JSONObject taskResult = proxmoxApi.waitForTaskToFinish(datacenterNode, taskStatus);
            String finalStatus = taskResult.getString("status");
            String exitStatus = taskResult.has("exitstatus") ? taskResult.getString("exitstatus") : null;

            // Debug logging to understand the exact values
            LOGGER.log(Level.FINE, "DEBUG: Clone task result for VM {0} - finalStatus='{1}', exitStatus='{2}', has_exitstatus={3}",
                      new Object[]{cloneName, finalStatus, exitStatus, taskResult.has("exitstatus")});

            // Proxmox tasks can have status "stopped" with exitstatus "OK" for success
            // or status "OK" for immediate success
            boolean isSuccess = "OK".equals(finalStatus) ||
                               ("stopped".equals(finalStatus) && "OK".equals(exitStatus));

            LOGGER.log(Level.FINE, "DEBUG: Success evaluation for VM {0} - isSuccess={1}, condition1={2}, condition2={3}",
                      new Object[]{cloneName, isSuccess, "OK".equals(finalStatus),
                                  ("stopped".equals(finalStatus) && "OK".equals(exitStatus))});

            if (isSuccess) {
                LOGGER.log(Level.INFO, "Clone task completed successfully for VM {0} (ID: {1}) - status: {2}, exitstatus: {3}",
                          new Object[]{cloneName, nextVmId.toString(), finalStatus, exitStatus});
            } else {
                String errorMsg = "Clone task failed with status: " + finalStatus;
                if (exitStatus != null) {
                    errorMsg += ", exit status: " + exitStatus;
                }
                if (taskResult.has("errors") && !taskResult.isNull("errors")) {
                    errorMsg += ", errors: " + taskResult.getString("errors");
                }
                LOGGER.log(Level.SEVERE, "Clone task failed for VM {0}: {1}", new Object[]{cloneName, errorMsg});
                throw new RuntimeException("Clone failed for VM " + cloneName + ": " + errorMsg);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting for the clone task of VM " + cloneName, e);
        } catch (LoginException | IOException | RuntimeException e) {
            String errorMessage = "Clone task failed for VM " + cloneName + " (ID: " + nextVmId + "): " + e.getMessage();
            LOGGER.log(Level.SEVERE, errorMessage, e);
            throw new RuntimeException(errorMessage, e);
        }
        
        return nextVmId;
    }

    private Integer getNextAvailableVmId(Connector proxmoxApi) throws LoginException, IOException {
        // Use per-datacenter synchronization instead of global lock to prevent blocking other datacenters
        synchronized (String.valueOf(this.datacenterNode).intern()) {
            // Use timestamp-based approach to reduce collisions
            long timestamp = System.currentTimeMillis();
            int baseId = 1000 + (int)(timestamp % 8000); // Spread IDs across 1000-9000 range

            // Get fresh VM list
            Map<Integer, String> existingVms = proxmoxApi.getQemuMachines();

            // Start from timestamp-based ID and search for available ID
            int vmId = baseId;
            int attempts = 0;

            while (existingVms.containsKey(vmId) && attempts < 10000) {
                vmId++;
                attempts++;

                // Wrap around if we exceed reasonable range
                if (vmId > 99999) {
                    vmId = 1000;
                }

                // Avoid infinite loop
                if (vmId == baseId && attempts > 100) {
                    throw new RuntimeException("Unable to find available VM ID after " + attempts + " attempts on node " + datacenterNode);
                }
            }

            if (existingVms.containsKey(vmId)) {
                throw new RuntimeException("No available VM IDs found in range 1000-99999 on node " + datacenterNode);
            }

            LOGGER.log(Level.FINE, "Selected VM ID {0} for new clone on node {1} (base: {2}, attempts: {3})",
                      new Object[]{String.valueOf(vmId), datacenterNode, String.valueOf(baseId), String.valueOf(attempts)});
            return vmId;
        }
    }

    private void startClonedVm(Connector proxmoxApi, Integer vmId, String cloneName)
            throws LoginException, IOException {
        LOGGER.log(Level.INFO, "Starting cloned VM {0} (ID: {1}) - clone has completed successfully",
                  new Object[]{cloneName, vmId.toString()});

        String startTaskId = proxmoxApi.startQemuMachine(datacenterNode, vmId);
        LOGGER.log(Level.INFO, "VM start task initiated for {0} (ID: {1}): {2}",
                  new Object[]{cloneName, vmId.toString(), startTaskId});

        // Wait for VM start task to complete
        try {
            JSONObject startTaskResult = proxmoxApi.waitForTaskToFinish(datacenterNode, startTaskId);
            String startStatus = startTaskResult.getString("status");
            String startExitStatus = startTaskResult.has("exitstatus") ? startTaskResult.getString("exitstatus") : null;

            // Proxmox tasks can have status "stopped" with exitstatus "OK" for success
            // or status "OK" for immediate success
            boolean isSuccess = "OK".equals(startStatus) ||
                               ("stopped".equals(startStatus) && "OK".equals(startExitStatus));

            if (isSuccess) {
                LOGGER.log(Level.INFO, "VM {0} (ID: {1}) started successfully - status: {2}, exitstatus: {3}",
                          new Object[]{cloneName, vmId.toString(), startStatus, startExitStatus});
            } else {
                String errorMsg = "VM start task failed with status: " + startStatus;
                if (startExitStatus != null) {
                    errorMsg += ", exit status: " + startExitStatus;
                }
                if (startTaskResult.has("errors") && !startTaskResult.isNull("errors")) {
                    errorMsg += ", errors: " + startTaskResult.getString("errors");
                }
                LOGGER.log(Level.WARNING, "VM start failed for {0}: {1}", new Object[]{cloneName, errorMsg});
                throw new RuntimeException("VM start failed for " + cloneName + ": " + errorMsg);
            }
        } catch (Exception e) {
            LOGGER.log(Level.SEVERE, "VM start task failed for " + cloneName + ": " + e.getMessage(), e);
            throw new RuntimeException("VM start failed for " + cloneName, e);
        }

        if (startupWaitingPeriodSeconds > 0) {
            LOGGER.log(Level.INFO, "Waiting additional {0} seconds for VM {1} to fully boot...",
                      new Object[]{startupWaitingPeriodSeconds, cloneName});
            try {
                Thread.sleep(startupWaitingPeriodSeconds * 1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOGGER.log(Level.WARNING, "Interrupted while waiting for VM startup", e);
            }
        }
    }

    private Object readResolve() {
        // Initialize transient fields after deserialization
        if (currentlyProvisioning == null) {
            currentlyProvisioning = new AtomicInteger(0);
        }
        if (labelSet == null) {
            // labelSet will be initialized lazily in getLabelAtoms()
        }
        // Initialize new fields with defaults for old configurations
        if (waitForGuestAgentTimeoutSeconds == 0) {
            waitForGuestAgentTimeoutSeconds = 120;
        }
        return this;
    }

    /**
     * Runs the post-clone command in the clone through the QEMU guest agent and waits for it. The
     * command prepares the agent, so the provisioning fails (and the clone is deleted) if the guest
     * agent does not answer, the command does not finish in time or exits with an error.
     */
    private void executePostCloneCommand(Connector proxmoxApi, Integer vmId, String vmName)
            throws LoginException, IOException, InterruptedException {
        LOGGER.log(Level.INFO, "Executing post-clone command on VM {0} (ID: {1})", new Object[] {vmName, vmId});

        if (!waitForGuestAgentReady(proxmoxApi, vmId, vmName)) {
            throw new IllegalStateException("The post-clone command could not run on " + vmName
                    + ": the QEMU guest agent did not answer within " + waitForGuestAgentTimeoutSeconds
                    + " seconds. Is the VM started and the guest agent installed and enabled?");
        }

        String pid = proxmoxApi.executeGuestCommand(datacenterNode, vmId, postCloneCommand);
        LOGGER.log(Level.FINE, "Post-clone command started with PID {0}", pid);

        long deadline = System.currentTimeMillis() + postCloneCommandTimeout * 1000L;
        JSONObject status = null;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(2000);
            status = proxmoxApi.getGuestCommandStatus(datacenterNode, vmId, pid);
            if (hasExited(status)) {
                break;
            }
            status = null;
        }
        if (status == null) {
            throw new IllegalStateException("The post-clone command did not finish within " + postCloneCommandTimeout
                    + " seconds on " + vmName);
        }

        int exitCode = status.optInt("exitcode", -1);
        String stdout = status.optString("out-data", "");
        String stderr = status.optString("err-data", "");
        if (!stdout.isEmpty()) {
            LOGGER.log(Level.INFO, "Post-clone command output on {0}: {1}", new Object[] {vmName, stdout});
        }
        if (exitCode != 0) {
            throw new IllegalStateException("The post-clone command failed on " + vmName + " with exit code " + exitCode
                    + (stderr.isEmpty() ? "" : ": " + stderr.trim()));
        }
        LOGGER.log(Level.INFO, "Post-clone command finished successfully on {0}", vmName);
    }

    /** @return whether the guest command status says the process exited; Proxmox versions differ in the type */
    static boolean hasExited(JSONObject status) {
        if (status == null || !status.has("exited")) {
            return false;
        }
        Object exited = status.get("exited");
        if (exited instanceof Boolean) {
            return (Boolean) exited;
        }
        if (exited instanceof Number) {
            return ((Number) exited).intValue() != 0;
        }
        String text = String.valueOf(exited);
        return "true".equalsIgnoreCase(text) || "1".equals(text);
    }

    /**
     * Waits until the QEMU guest agent of the VM answers, at most
     * {@link #getWaitForGuestAgentTimeoutSeconds()} seconds.
     *
     * @return whether the guest agent answered in time
     */
    private boolean waitForGuestAgentReady(Connector proxmoxApi, Integer vmId, String vmName)
            throws InterruptedException {
        LOGGER.log(Level.INFO, "Waiting for the QEMU guest agent on VM {0} (ID: {1})", new Object[] {vmName, vmId});
        long deadline = System.currentTimeMillis() + waitForGuestAgentTimeoutSeconds * 1000L;
        while (true) {
            try {
                if (proxmoxApi.isGuestAgentAvailable(datacenterNode, vmId)) {
                    LOGGER.log(Level.INFO, "QEMU guest agent is ready on VM {0}", vmName);
                    return true;
                }
            } catch (LoginException | RuntimeException e) {
                LOGGER.log(Level.FINE, "Guest agent of VM " + vmName + " is not ready yet", e);
            }
            if (System.currentTimeMillis() >= deadline) {
                LOGGER.log(Level.WARNING, "QEMU guest agent did not answer within {0} seconds on VM {1}", new Object[] {
                    waitForGuestAgentTimeoutSeconds, vmName
                });
                return false;
            }
            Thread.sleep(5000);
        }
    }

    public String getTemplateName() { return templateName; }
    public String getLabels() { return labels; }
    public String getRemoteFS() { return remoteFS; }
    public String getNumExecutors() { return numExecutors; }
    public String getDatacenterNode() { return datacenterNode; }
    public String getTemplateVmId() { return templateVmId; }
    public String getSnapshotName() { return snapshotName; }
    public int getInstanceCap() { return instanceCap; }
    public int getMaxIdleMinutes() { return maxIdleMinutes; }
    public int getLimitedBuildsBeforeDisconnect() { return limitedBuildsBeforeDisconnect; }
    public boolean getStartVM() { return startVM; }
    public boolean getLinkedClone() { return linkedClone; }
    public int getStartupWaitingPeriodSeconds() { return startupWaitingPeriodSeconds; }
    public ComputerLauncher getLauncher() { return launcher; }
    public RetentionStrategy<?> getRetentionStrategy() { return retentionStrategy; }
    public List<? extends NodeProperty<?>> getNodeProperties() { return nodeProperties; }
    public String getPostCloneCommand() { return postCloneCommand; }
    public int getPostCloneCommandTimeout() { return postCloneCommandTimeout; }
    public boolean getRunPostCloneCommand() { return runPostCloneCommand; }
    public boolean getWaitForGuestAgent() { return waitForGuestAgent; }
    public int getWaitForGuestAgentTimeoutSeconds() { return waitForGuestAgentTimeoutSeconds; }
    public boolean getForceCleanupRunningVMs() { return forceCleanupRunningVMs; }

    @Extension
    public static class DescriptorImpl extends Descriptor<ProxmoxCloudSlaveTemplate> {

        @Override
        public String getDisplayName() {
            return "Proxmox agent template";
        }

        /**
         * @return the datacenters a template form belongs to: the saved datacenters with the
         *     hostname (and credential) of the enclosing datacenter form. A datacenter that is not
         *     saved yet has no match; then all datacenters are offered, as before.
         */
        static List<Datacenter> datacentersOf(String hostname, String credentialsId) {
            List<Datacenter> all = new ArrayList<>();
            List<Datacenter> matching = new ArrayList<>();
            String host = Util.fixEmptyAndTrim(hostname);
            String credential = Util.fixEmptyAndTrim(credentialsId);
            for (Cloud cloud : Jenkins.get().clouds) {
                if (!(cloud instanceof Datacenter)) {
                    continue;
                }
                Datacenter datacenter = (Datacenter) cloud;
                all.add(datacenter);
                if (host != null
                        && host.equals(Util.fixEmptyAndTrim(datacenter.getHostname()))
                        && (credential == null || credential.equals(datacenter.getCredentialsId()))) {
                    matching.add(datacenter);
                }
            }
            return matching.isEmpty() ? all : matching;
        }

        @POST
        public ListBoxModel doFillDatacenterNodeItems(
                @RelativePath("..") @QueryParameter String hostname,
                @RelativePath("..") @QueryParameter String credentialsId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            ListBoxModel items = new ListBoxModel();
            // The node is optional: the datacenter knows where a virtual machine is.
            items.add("[Automatic]", "");
            Set<String> seen = new HashSet<>();
            for (Datacenter datacenter : datacentersOf(hostname, credentialsId)) {
                for (String node : datacenter.getNodes()) {
                    if (seen.add(node)) {
                        items.add(node);
                    }
                }
            }
            return items;
        }

        @POST
        public ListBoxModel doFillTemplateVmIdItems(
                @RelativePath("..") @QueryParameter String hostname,
                @RelativePath("..") @QueryParameter String credentialsId,
                @QueryParameter String datacenterNode) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            ListBoxModel items = new ListBoxModel();
            items.add("[Select]", "");
            // Without a node the virtual machines of all nodes are offered
            for (Datacenter datacenter : datacentersOf(hostname, credentialsId)) {
                Map<Integer, String> machines = datacenter.getQemuMachines(datacenterNode);
                for (Map.Entry<Integer, String> entry : machines.entrySet()) {
                    items.add(entry.getValue() + " (" + entry.getKey() + ")", entry.getKey().toString());
                }
            }
            return items;
        }

        @POST
        public ListBoxModel doFillSnapshotNameItems(
                @RelativePath("..") @QueryParameter String hostname,
                @RelativePath("..") @QueryParameter String credentialsId,
                @QueryParameter String datacenterNode,
                @QueryParameter String templateVmId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            ListBoxModel items = new ListBoxModel();
            items.add("[Select]", "");
            if (templateVmId != null && !templateVmId.isEmpty()) {
                try {
                    Integer vmId = Integer.parseInt(templateVmId);
                    for (Datacenter datacenter : datacentersOf(hostname, credentialsId)) {
                        for (String snapshot : datacenter.getQemuMachineSnapshots(datacenterNode, vmId)) {
                            items.add(snapshot);
                        }
                    }
                } catch (NumberFormatException e) {
                    // Invalid VM ID
                }
            }
            return items;
        }

        public FormValidation doCheckInstanceCap(@QueryParameter String value) {
            try {
                int cap = Integer.parseInt(value);
                if (cap < 0) {
                    return FormValidation.error("Instance cap must be non-negative");
                }
                if (cap > 100) {
                    return FormValidation.warning("Large instance cap may consume significant resources");
                }
                return FormValidation.ok();
            } catch (NumberFormatException e) {
                return FormValidation.error("Instance cap must be a valid integer");
            }
        }

        public FormValidation doCheckMaxIdleMinutes(@QueryParameter String value) {
            try {
                int minutes = Integer.parseInt(value);
                if (minutes < 0) {
                    return FormValidation.error("Max idle minutes must be non-negative");
                }
                return FormValidation.ok();
            } catch (NumberFormatException e) {
                return FormValidation.error("Max idle minutes must be a valid integer");
            }
        }

        public FormValidation doCheckTemplateVmId(@QueryParameter String value) {
            if (value == null || value.trim().isEmpty()) {
                return FormValidation.error("Template VM ID is required");
            }
            try {
                Integer.parseInt(value);
                return FormValidation.ok();
            } catch (NumberFormatException e) {
                return FormValidation.error("Template VM ID must be a valid integer");
            }
        }

        @POST  
        public FormValidation doCheckTemplateVMStatus(
                @QueryParameter String hostname,
                @QueryParameter String credentialsId,
                @QueryParameter String datacenterNode,
                @QueryParameter String templateVmId) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            
            if (templateVmId == null || templateVmId.isEmpty()) {
                return FormValidation.error("Please select a template VM ID");
            }
            
            try {
                Integer vmId = Integer.parseInt(templateVmId);
                for (Datacenter datacenter : datacentersOf(hostname, credentialsId)) {
                    Connector pveApi = datacenter.proxmoxInstance();
                    
                    boolean isRunning = pveApi.isQemuMachineRunning(datacenterNode, vmId);
                    JSONObject status = pveApi.getQemuMachineStatus(datacenterNode, vmId);
                    String vmStatus = status.getString("status");
                    String uptime = status.optString("uptime", "N/A");
                    
                    StringBuilder statusMessage = new StringBuilder();
                    statusMessage.append("Template VM ").append(vmId).append(" Status: ").append(vmStatus);
                    if (isRunning) {
                        statusMessage.append(" (Running)");
                        if (!uptime.equals("N/A")) {
                            statusMessage.append(", Uptime: ").append(uptime).append("s");
                        }
                    } else {
                        statusMessage.append(" (Stopped)");
                    }
                    
                    return FormValidation.ok(statusMessage.toString());
                }
                return FormValidation.error("No Proxmox datacenter found");
            } catch (NumberFormatException e) {
                return FormValidation.error("Invalid VM ID format");
            } catch (LoginException e) {
                return FormValidation.error("Login Failed: " + e.getMessage());
            } catch (Exception e) {
                return FormValidation.error("Status Check Failed: " + e.getMessage());
            }
        }
        
        public List<Descriptor<RetentionStrategy<?>>> getRetentionStrategyDescriptors() {
            return Jenkins.get().getDescriptorList(RetentionStrategy.class);
        }
    }
}