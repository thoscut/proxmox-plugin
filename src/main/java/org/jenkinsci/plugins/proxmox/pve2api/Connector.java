package org.jenkinsci.plugins.proxmox.pve2api;

import hudson.util.Secret;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import javax.security.auth.login.LoginException;
import kong.unirest.HttpRequest;
import kong.unirest.HttpResponse;
import kong.unirest.JsonNode;
import kong.unirest.Unirest;
import kong.unirest.UnirestException;
import kong.unirest.UnirestInstance;
import kong.unirest.json.JSONArray;
import kong.unirest.json.JSONException;
import kong.unirest.json.JSONObject;

/**
 * Minimal client for the Proxmox VE API ({@code /api2/json}).
 *
 * <p>A single instance is shared by all agents of a {@code Datacenter}, so the
 * authentication state is guarded and requests can be made from several threads.
 */
public class Connector implements AutoCloseable {

    public static final long WAIT_TIME_MS = 1000;
    static final long DEFAULT_TASK_TIMEOUT_MS = 10 * 60 * 1000; // 10 minutes
    static final int DEFAULT_PORT = 8006;
    private static final int CONNECT_TIMEOUT_MS = 10 * 1000;
    static final int SOCKET_TIMEOUT_MS = 60 * 1000;
    // Proxmox tickets are valid for 2 hours; renew a bit earlier to avoid races with the expiry.
    static final long TICKET_LIFETIME_MS = 110 * 60 * 1000;

    private final ProxmoxAuth auth;
    final String baseURL;

    // A virtual machine moves to another node when it is migrated, so its location is only trusted for a
    // while. A virtual machine that is not listed may have just been created, so that is trusted even shorter.
    static final long VM_LOCATION_LIFETIME_MS = 30 * 1000;
    static final long VM_LOCATION_MISS_LIFETIME_MS = 2 * 1000;

    private volatile Ticket ticket;
    private volatile VmLocations vmLocations;
    private long vmLocationLifetimeMs = VM_LOCATION_LIFETIME_MS;
    private long vmLocationMissLifetimeMs = VM_LOCATION_MISS_LIFETIME_MS;
    private final UnirestInstance unirest;
    private long taskTimeoutMs = DEFAULT_TASK_TIMEOUT_MS;

    private static final Logger LOGGER = Logger.getLogger(Connector.class.getName());

    /** Authentication ticket and CSRF token, which always belong together. */
    private static final class Ticket {
        final String authTicket;
        final String csrfPreventionToken;
        final long issuedAtMs;

        Ticket(String authTicket, String csrfPreventionToken, long issuedAtMs) {
            this.authTicket = authTicket;
            this.csrfPreventionToken = csrfPreventionToken;
            this.issuedAtMs = issuedAtMs;
        }
    }

    /** The QEMU virtual machines of the whole datacenter and the nodes they were on when it was read. */
    private static final class VmLocations {
        final Map<Integer, String> nodes = new TreeMap<>();
        final Map<Integer, String> names = new TreeMap<>();
        final long readAtMs = System.currentTimeMillis();

        boolean isOlderThan(long lifetimeMs) {
            return System.currentTimeMillis() - readAtMs >= lifetimeMs;
        }
    }

    public Connector(String hostname, String username, String realm, Secret password) {
        this(hostname, username, realm, password, false);
    }

    public Connector(String hostname, String username, String realm, Secret password, Boolean ignoreSSL) {
        this(hostname, ProxmoxAuth.usernamePassword(username, realm, password), ignoreSSL);
    }

    public Connector(String hostname, ProxmoxAuth auth, Boolean ignoreSSL) {
        this(auth, baseUrlOf(hostname), !Boolean.TRUE.equals(ignoreSSL));
    }

    private Connector(ProxmoxAuth auth, String baseURL, boolean verifySsl) {
        this.auth = auth;

        this.unirest = Unirest.spawnInstance();
        unirest.config().verifySsl(verifySsl).connectTimeout(CONNECT_TIMEOUT_MS).socketTimeout(SOCKET_TIMEOUT_MS);

        this.baseURL = baseURL;
    }

    /** Only for tests, which talk to a local stub of the Proxmox API over plain HTTP. */
    static Connector forBaseUrl(String baseURL, ProxmoxAuth auth) {
        return new Connector(auth, baseURL, true);
    }

    private static String baseUrlOf(String hostname) {
        int port = DEFAULT_PORT;
        String host = normalizeHost(hostname);
        try {
            URI uri = new URI("https://" + host);
            if (uri.getHost() != null) {
                host = uri.getHost();
            }
            if (uri.getPort() != -1) {
                port = uri.getPort();
            }
        } catch (URISyntaxException e) {
            LOGGER.log(Level.WARNING, "Failed to parse hostname URI: " + hostname, e);
        }
        return "https://" + host + ":" + port + "/api2/json/";
    }

    /**
     * Strips a scheme, a path and surrounding whitespace that users tend to paste
     * into the hostname field, e.g. {@code https://pve.example.com:8006/}.
     */
    static String normalizeHost(String hostname) {
        if (hostname == null) {
            return "";
        }
        String host = hostname.trim();
        int schemeEnd = host.indexOf("://");
        if (schemeEnd >= 0) {
            host = host.substring(schemeEnd + 3);
        }
        int pathStart = host.indexOf('/');
        if (pathStart >= 0) {
            host = host.substring(0, pathStart);
        }
        // A bare IPv6 address needs brackets to be a valid URI host.
        if (host.indexOf(':') != host.lastIndexOf(':') && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        return host;
    }

    // Proxmox's own syntax for node names, snapshot names and task ids (UPIDs).
    private static final Pattern NODE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]*");
    private static final Pattern SNAPSHOT_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*");
    // UPIDs contain the user id, which may be any non-blank text without ':' or '/', e.g. john.doe+ci@ldap!token.
    // '/' would act as a path separator on the server even when encoded; everything else is encoded.
    private static final Pattern TASK_ID = Pattern.compile("UPID:[^\\s/%]+");

    static String nodeSegment(String node) throws ProxmoxException {
        if (node == null || !NODE_NAME.matcher(node).matches()) {
            throw new ProxmoxException("Invalid Proxmox node name: '" + node + "'");
        }
        return node;
    }

    static String snapshotSegment(String snapshotName) throws ProxmoxException {
        if (snapshotName == null || !SNAPSHOT_NAME.matcher(snapshotName).matches()) {
            throw new ProxmoxException("Invalid snapshot name: '" + snapshotName + "'");
        }
        return snapshotName;
    }

    static String taskSegment(String taskId) throws ProxmoxException {
        if (taskId == null || !TASK_ID.matcher(taskId).matches()) {
            throw new ProxmoxException("Invalid Proxmox task id: '" + taskId + "'");
        }
        return taskId;
    }

    /**
     * Encodes a single path segment of an API URL. Values are additionally validated against
     * Proxmox's own syntax (see {@link #nodeSegment}, {@link #snapshotSegment}, {@link #taskSegment}),
     * because the server decodes the path before routing it, so an encoded slash would still
     * act as a separator there.
     */
    static String encodePathSegment(String segment) throws ProxmoxException {
        if (segment == null || segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
            throw new ProxmoxException("Invalid value for an API path segment: '" + segment + "'");
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '.'
                    || c == '_'
                    || c == '~'
                    || c == ':'
                    || c == '@') {
                sb.append(c);
            } else {
                sb.append('%').append(String.format("%02X", b & 0xFF));
            }
        }
        return sb.toString();
    }

    private static String vmidSegment(Integer vmid) throws ProxmoxException {
        if (vmid == null || vmid < 1) {
            throw new ProxmoxException("Invalid virtual machine id: " + vmid);
        }
        return vmid.toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * @param node the node the virtual machine is expected on; may be blank. It is only used if the
     *     datacenter does not report where the virtual machine is, see {@link #currentNode}.
     */
    private String qemuPath(String node, Integer vmid) throws LoginException, ProxmoxException {
        // Validate before the first request, so no request is sent for invalid values.
        String vm = vmidSegment(vmid);
        String expectedNode = isBlank(node) ? null : nodeSegment(node.trim());
        return "nodes/" + nodeSegment(currentNode(expectedNode, vmid)) + "/qemu/" + vm;
    }

    /**
     * Virtual machine ids are unique in a datacenter, so the datacenter knows on which node a
     * virtual machine is. That node is used, because a virtual machine that was migrated is no
     * longer on the node it was configured with.
     *
     * @return the node the virtual machine is on; {@code expectedNode} if the datacenter cannot
     *     tell, for example because the account may not see the virtual machine in the listing
     * @throws ProxmoxException if the node is unknown and no expected node was given
     */
    private String currentNode(String expectedNode, Integer vmid) throws LoginException, ProxmoxException {
        String node;
        try {
            node = findNodeOfQemuMachine(vmid);
        } catch (ProxmoxException e) {
            if (expectedNode == null) {
                throw e;
            }
            LOGGER.log(Level.FINE, "Could not look up the node of virtual machine " + vmid, e);
            return expectedNode;
        }
        if (node != null) {
            return node;
        }
        if (expectedNode == null) {
            throw new ProxmoxException("Virtual machine " + vmid + " was not found on any node of the datacenter."
                    + " It does not exist, or the account lacks the permission VM.Audit to see it.");
        }
        return expectedNode;
    }

    /**
     * @return the node the QEMU virtual machine is on at the moment, or {@code null} if the
     *     datacenter does not list it
     */
    public String findNodeOfQemuMachine(Integer vmid) throws LoginException, ProxmoxException {
        VmLocations locations = vmLocations;
        if (locations != null && !locations.isOlderThan(vmLocationLifetimeMs)) {
            String node = locations.nodes.get(vmid);
            if (node != null || !locations.isOlderThan(vmLocationMissLifetimeMs)) {
                return node;
            }
        }
        return readVmLocations().nodes.get(vmid);
    }

    private VmLocations readVmLocations() throws LoginException, ProxmoxException {
        String url = "cluster/resources?type=vm";
        JSONArray resources = dataArray(getJSONResource(url), url);
        VmLocations locations = new VmLocations();
        for (int i = 0; i < resources.length(); i++) {
            JSONObject vm = resources.getJSONObject(i);
            // The listing also contains containers ("lxc")
            if (!"qemu".equals(vm.optString("type")) || !vm.has("vmid")) {
                continue;
            }
            int vmid = vm.getInt("vmid");
            String node = vm.optString("node", null);
            if (node != null) {
                locations.nodes.put(vmid, node);
            }
            locations.names.put(vmid, vm.optString("name", "VM " + vmid));
        }
        vmLocations = locations;
        return locations;
    }

    /**
     * Tasks are kept by the node they ran on, which is part of their id:
     * {@code UPID:<node>:<pid>:...}. The node of the virtual machine may be another one by now.
     */
    static String taskNode(String node, String taskId) {
        String[] parts = taskId == null ? new String[0] : taskId.split(":");
        if (parts.length > 2 && "UPID".equals(parts[0]) && NODE_NAME.matcher(parts[1]).matches()) {
            return parts[1];
        }
        return node;
    }

    /** Only for tests, which cannot wait until the location of a virtual machine is looked up again. */
    void setVmLocationLifetimeMs(long lifetimeMs, long missLifetimeMs) {
        this.vmLocationLifetimeMs = lifetimeMs;
        this.vmLocationMissLifetimeMs = missLifetimeMs;
    }

    /** Only for tests, which cannot wait ten minutes for a task to time out. */
    void setTaskTimeoutMs(long taskTimeoutMs) {
        this.taskTimeoutMs = taskTimeoutMs;
    }

    private boolean usesApiToken() {
        return auth instanceof ProxmoxAuth.ApiToken;
    }

    /**
     * Verifies the credentials. With a username and password this obtains an authentication
     * ticket; an API token needs no login, so it is checked with a request to {@code version}.
     */
    public synchronized void login() throws LoginException {
        if (auth == null) {
            throw new LoginException("No Proxmox credentials configured");
        }
        if (usesApiToken()) {
            ProxmoxAuth.ApiToken token = (ProxmoxAuth.ApiToken) auth;
            if (!token.isValidFormat()) {
                throw new LoginException("The API token must have the form user@realm!tokenid=secret");
            }
            try {
                getJSONResource("version");
            } catch (ProxmoxException e) {
                throw loginException("API token was rejected: " + e.getMessage(), e);
            }
            return;
        }
        ProxmoxAuth.UsernamePassword credentials = (ProxmoxAuth.UsernamePassword) auth;
        HttpResponse<JsonNode> response;
        try {
            response = unirest.post(baseURL + "access/ticket")
                    .field("username", credentials.getUserAtRealm())
                    .field("password", credentials.getPlainPassword())
                    .asJson();
        } catch (UnirestException e) {
            throw loginException("Could not connect to " + baseURL + ": " + e.getMessage(), e);
        }
        if (!response.isSuccess()) {
            throw new LoginException("Login failed with HTTP " + response.getStatus() + " " + response.getStatusText());
        }
        try {
            JSONObject data = response.getBody().getObject().getJSONObject("data");
            ticket = new Ticket(
                    data.getString("ticket"), data.getString("CSRFPreventionToken"), System.currentTimeMillis());
        } catch (RuntimeException e) {
            throw loginException("Failed reading JSON response", e);
        }
    }

    private static LoginException loginException(String message, Throwable cause) {
        LoginException e = new LoginException(message);
        e.initCause(cause);
        return e;
    }

    private synchronized void checkIfAuthTicketIsValid() throws LoginException {
        if (usesApiToken()) {
            return;
        }
        Ticket current = ticket;
        if (current == null || System.currentTimeMillis() - current.issuedAtMs >= TICKET_LIFETIME_MS) {
            login();
        }
    }

    private synchronized Ticket validTicket() throws LoginException {
        checkIfAuthTicketIsValid();
        return ticket;
    }

    /** Drops the ticket that got rejected, unless another thread already renewed it. */
    private synchronized void invalidate(Ticket stale) {
        if (ticket == stale) {
            ticket = null;
        }
    }

    private JsonNode execute(String apiUrl, Supplier<HttpRequest<?>> requestFactory)
            throws LoginException, ProxmoxException {
        Ticket t = validTicket();
        HttpResponse<JsonNode> response = send(requestFactory, t);
        if (response.getStatus() == 401 && !usesApiToken()) {
            // The ticket was revoked or expired early, so log in once more and retry.
            invalidate(t);
            response = send(requestFactory, validTicket());
        }
        if (!response.isSuccess()) {
            throw new ProxmoxException("Proxmox API request '" + apiUrl + "' failed with HTTP " + response.getStatus()
                    + " " + response.getStatusText() + errorDetail(response));
        }
        JsonNode body = response.getBody();
        if (body == null || body.getObject() == null) {
            throw new ProxmoxException("Proxmox API request '" + apiUrl + "' returned no JSON object");
        }
        return body;
    }

    /**
     * Proxmox explains most errors in the status line, but some (for example of the guest agent)
     * only in the {@code message} attribute of the body.
     */
    private static String errorDetail(HttpResponse<JsonNode> response) {
        try {
            JsonNode body = response.getBody();
            if (body == null || body.getObject() == null) {
                return "";
            }
            String message = body.getObject().optString("message", "").trim();
            String statusText = response.getStatusText() == null ? "" : response.getStatusText();
            return message.isEmpty() || statusText.contains(message) ? "" : " (" + message + ")";
        } catch (RuntimeException e) {
            return "";
        }
    }

    private HttpResponse<JsonNode> send(Supplier<HttpRequest<?>> requestFactory, Ticket t) throws ProxmoxException {
        try {
            HttpRequest<?> request = requestFactory.get();
            if (usesApiToken()) {
                request.header("Authorization", ((ProxmoxAuth.ApiToken) auth).getAuthorizationHeader());
            } else {
                request.header("Cookie", "PVEAuthCookie=" + t.authTicket);
                request.header("CSRFPreventionToken", t.csrfPreventionToken);
            }
            return request.asJson();
        } catch (UnirestException e) {
            throw new ProxmoxException("Could not reach Proxmox at " + baseURL + ": " + e.getMessage(), e);
        }
    }

    private JsonNode getJSONResource(String apiUrl) throws LoginException, ProxmoxException {
        return execute(apiUrl, () -> unirest.get(baseURL + apiUrl));
    }

    private JsonNode postJSONResource(String apiUrl, String body) throws LoginException, ProxmoxException {
        return execute(apiUrl, () -> unirest.post(baseURL + apiUrl)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .body(body));
    }

    private JsonNode deleteJSONResource(String apiUrl) throws LoginException, ProxmoxException {
        return execute(apiUrl, () -> unirest.delete(baseURL + apiUrl));
    }

    private static String formEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static JSONObject dataObject(JsonNode node, String apiUrl) throws ProxmoxException {
        try {
            return node.getObject().getJSONObject("data");
        } catch (JSONException e) {
            throw new ProxmoxException("Unexpected response from '" + apiUrl + "': " + e.getMessage(), e);
        }
    }

    private static JSONArray dataArray(JsonNode node, String apiUrl) throws ProxmoxException {
        try {
            return node.getObject().getJSONArray("data");
        } catch (JSONException e) {
            throw new ProxmoxException("Unexpected response from '" + apiUrl + "': " + e.getMessage(), e);
        }
    }

    private static String dataString(JsonNode node, String apiUrl) throws ProxmoxException {
        try {
            return node.getObject().getString("data");
        } catch (JSONException e) {
            throw new ProxmoxException("Unexpected response from '" + apiUrl + "': " + e.getMessage(), e);
        }
    }

    public List<String> getNodes() throws LoginException, ProxmoxException {
        List<String> res = new ArrayList<>();
        JSONArray nodes = dataArray(getJSONResource("nodes"), "nodes");
        for (int i = 0; i < nodes.length(); i++) {
            String node = nodes.getJSONObject(i).optString("node", null);
            if (node != null) {
                res.add(node);
            }
        }
        return res;
    }

    public JSONObject getTaskStatus(String node, String taskId) throws LoginException, ProxmoxException {
        String task = encodePathSegment(taskSegment(taskId));
        String url = "nodes/" + nodeSegment(taskNode(node, taskId)) + "/tasks/" + task + "/status";
        return dataObject(getJSONResource(url), url);
    }

    public JSONObject getQemuMachineStatus(String node, Integer vmid) throws LoginException, ProxmoxException {
        String url = qemuPath(node, vmid) + "/status/current";
        return dataObject(getJSONResource(url), url);
    }

    public boolean isQemuMachineRunning(String node, Integer vmid) throws LoginException, ProxmoxException {
        return "running".equals(getQemuMachineStatus(node, vmid).optString("status"));
    }

    /**
     * Polls a task until it is no longer running.
     *
     * @return the final task status
     * @throws ProxmoxException if the task is still running after the timeout
     */
    public JSONObject waitForTaskToFinish(String node, String taskId)
            throws LoginException, InterruptedException, ProxmoxException {
        long startTime = System.currentTimeMillis();
        while (true) {
            JSONObject lastTaskStatus = getTaskStatus(node, taskId);
            if (!"running".equals(lastTaskStatus.optString("status"))) {
                return lastTaskStatus;
            }
            if (System.currentTimeMillis() - startTime > taskTimeoutMs) {
                throw new ProxmoxException("Task " + taskId + " on node " + node + " did not finish within "
                        + (taskTimeoutMs / 1000) + " seconds");
            }
            Thread.sleep(WAIT_TIME_MS);
        }
    }

    /**
     * @return {@code true} if the task status describes a task that finished without error.
     */
    public static boolean isTaskSuccessful(JSONObject taskStatus) {
        return taskStatus != null
                && "stopped".equals(taskStatus.optString("status"))
                && "OK".equals(taskStatus.optString("exitstatus"));
    }

    /**
     * @return the QEMU virtual machines of all nodes of the datacenter, keyed and sorted by VM id,
     *     with their names as values.
     */
    public Map<Integer, String> getQemuMachines() throws LoginException, ProxmoxException {
        return new TreeMap<>(readVmLocations().names);
    }

    /**
     * @param node the node to list; if blank, the virtual machines of all nodes are listed
     * @return the QEMU virtual machines, keyed and sorted by VM id, with their names as values.
     */
    public Map<Integer, String> getQemuMachines(String node) throws LoginException, ProxmoxException {
        if (isBlank(node)) {
            return getQemuMachines();
        }
        Map<Integer, String> res = new TreeMap<>();
        String url = "nodes/" + nodeSegment(node) + "/qemu";
        JSONArray qemuVMs = dataArray(getJSONResource(url), url);
        for (int i = 0; i < qemuVMs.length(); i++) {
            JSONObject vm = qemuVMs.getJSONObject(i);
            if (!vm.has("vmid")) {
                continue;
            }
            int vmid = vm.getInt("vmid");
            res.put(vmid, vm.optString("name", "VM " + vmid));
        }
        return res;
    }

    public List<String> getQemuMachineSnapshots(String node, Integer vmid) throws LoginException, ProxmoxException {
        List<String> res = new ArrayList<>();
        String url = qemuPath(node, vmid) + "/snapshot";
        JSONArray snapshots = dataArray(getJSONResource(url), url);
        for (int i = 0; i < snapshots.length(); i++) {
            String name = snapshots.getJSONObject(i).optString("name", null);
            if (name != null) {
                res.add(name);
            }
        }
        return res;
    }

    public String rollbackQemuMachineSnapshot(String node, Integer vmid, String snapshotName)
            throws LoginException, ProxmoxException {
        String snapshot = snapshotSegment(snapshotName);
        String url = qemuPath(node, vmid) + "/snapshot/" + snapshot + "/rollback";
        return dataString(postJSONResource(url, ""), url);
    }

    public String startQemuMachine(String node, Integer vmid) throws LoginException, ProxmoxException {
        String url = qemuPath(node, vmid) + "/status/start";
        return dataString(postJSONResource(url, ""), url);
    }

    public String stopQemuMachine(String node, Integer vmid) throws LoginException, ProxmoxException {
        String url = qemuPath(node, vmid) + "/status/stop";
        return dataString(postJSONResource(url, ""), url);
    }

    public String shutdownQemuMachine(String node, Integer vmid) throws LoginException, ProxmoxException {
        String url = qemuPath(node, vmid) + "/status/shutdown";
        return dataString(postJSONResource(url, ""), url);
    }

    // ------------------------------------------------------------------
    // Cluster and node information
    // ------------------------------------------------------------------

    public JSONObject getNodeStatus(String node) throws LoginException, ProxmoxException {
        String url = "nodes/" + nodeSegment(node) + "/status";
        return dataObject(getJSONResource(url), url);
    }

    public JSONObject getClusterStatus() throws LoginException, ProxmoxException {
        return getJSONResource("cluster/status").getObject();
    }

    public JSONObject getNodeResources(String node) throws LoginException, ProxmoxException {
        return getJSONResource("nodes/" + nodeSegment(node) + "/rrd?timeframe=hour")
                .getObject();
    }

    /**
     * @return the raw entries Proxmox reports for the QEMU virtual machines of a node (status, cpu, memory, ...)
     */
    public List<JSONObject> getQemuMachineDetails(String node) throws LoginException, ProxmoxException {
        List<JSONObject> res = new ArrayList<>();
        String url = "nodes/" + nodeSegment(node) + "/qemu";
        JSONArray qemuVMs = dataArray(getJSONResource(url), url);
        for (int i = 0; i < qemuVMs.length(); i++) {
            res.add(qemuVMs.getJSONObject(i));
        }
        return res;
    }

    // ------------------------------------------------------------------
    // Snapshots
    // ------------------------------------------------------------------

    public String createQemuMachineSnapshot(String node, Integer vmid, String snapshotName)
            throws LoginException, ProxmoxException {
        return createQemuMachineSnapshot(node, vmid, snapshotName, null, true);
    }

    public String createQemuMachineSnapshot(
            String node, Integer vmid, String snapshotName, String description, boolean includeRam)
            throws LoginException, ProxmoxException {
        StringBuilder body = new StringBuilder("snapname=").append(formEncode(snapshotSegment(snapshotName)));
        if (description != null && !description.isEmpty()) {
            body.append("&description=").append(formEncode(description));
        }
        if (includeRam) {
            body.append("&vmstate=1");
        }
        String url = qemuPath(node, vmid) + "/snapshot";
        return dataString(postJSONResource(url, body.toString()), url);
    }

    public String deleteQemuMachineSnapshot(String node, Integer vmid, String snapshotName)
            throws LoginException, ProxmoxException {
        String snapshot = snapshotSegment(snapshotName);
        String url = qemuPath(node, vmid) + "/snapshot/" + snapshot;
        return dataString(deleteJSONResource(url), url);
    }

    // ------------------------------------------------------------------
    // Cloning, templates and deletion
    // ------------------------------------------------------------------

    public String cloneQemuMachine(String node, Integer vmid, Integer newid, String name)
            throws LoginException, ProxmoxException {
        return cloneQemuMachine(node, vmid, newid, name, true);
    }

    public String cloneQemuMachine(String node, Integer vmid, Integer newid, String name, boolean fullClone)
            throws LoginException, ProxmoxException {
        return cloneQemuMachine(node, vmid, newid, name, fullClone, null);
    }

    public String cloneQemuMachine(
            String node, Integer vmid, Integer newid, String name, boolean fullClone, String snapname)
            throws LoginException, ProxmoxException {
        StringBuilder body = new StringBuilder("newid=").append(vmidSegment(newid));
        if (name != null && !name.isEmpty()) {
            body.append("&name=").append(formEncode(name));
        }
        if (!fullClone) {
            body.append("&full=0");
        }
        if (snapname != null && !snapname.isEmpty()) {
            body.append("&snapname=").append(formEncode(snapshotSegment(snapname)));
        }
        String url = qemuPath(node, vmid) + "/clone";
        return dataString(postJSONResource(url, body.toString()), url);
    }

    public String convertQemuMachineToTemplate(String node, Integer vmid) throws LoginException, ProxmoxException {
        String url = qemuPath(node, vmid) + "/template";
        return dataString(postJSONResource(url, ""), url);
    }

    /**
     * @return the id of the deletion task, or a plain message if Proxmox finished the deletion at once
     */
    public String deleteQemuMachine(String node, Integer vmid) throws LoginException, ProxmoxException {
        String url = qemuPath(node, vmid);
        JSONObject response = deleteJSONResource(url).getObject();
        if (response.has("data") && !response.isNull("data")) {
            return String.valueOf(response.get("data"));
        }
        return "VM deletion completed";
    }

    // ------------------------------------------------------------------
    // Pause, resume and hibernate
    // ------------------------------------------------------------------

    public String pauseQemuMachine(String node, Integer vmid) throws LoginException, ProxmoxException {
        String url = qemuPath(node, vmid) + "/status/suspend";
        return dataString(postJSONResource(url, ""), url);
    }

    public String resumeQemuMachine(String node, Integer vmid) throws LoginException, ProxmoxException {
        String url = qemuPath(node, vmid) + "/status/resume";
        return dataString(postJSONResource(url, ""), url);
    }

    public String hibernateQemuMachine(String node, Integer vmid) throws LoginException, ProxmoxException {
        String url = qemuPath(node, vmid) + "/status/suspend";
        return dataString(postJSONResource(url, "todisk=1"), url);
    }

    // ------------------------------------------------------------------
    // QEMU guest agent
    // ------------------------------------------------------------------

    private static final String POWERSHELL_EXE = "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe";
    private static final String CMD_EXE = "C:\\Windows\\System32\\cmd.exe";
    private static final String[] WINDOWS_COMMAND_PREFIXES = {
        "dir", "powershell", "cmd", "type", "copy", "del", "move", "echo", "set", "ipconfig", "netstat"
    };

    private static boolean looksLikeWindowsCommand(String lowerCaseCommand) {
        if (lowerCaseCommand.contains(":\\") || lowerCaseCommand.contains("curl.exe")) {
            return true;
        }
        for (String prefix : WINDOWS_COMMAND_PREFIXES) {
            if (lowerCaseCommand.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Splits a command line into the argument vector the QEMU guest agent expects. Windows commands
     * are recognised by their well known prefixes and run through {@code cmd.exe} or PowerShell,
     * everything else is run as one command line through {@code /bin/sh -c}.
     */
    static List<String> guestCommandArguments(String command) {
        String lower = command.toLowerCase(Locale.ROOT);
        List<String> arguments = new ArrayList<>();
        String remainder;
        if (!looksLikeWindowsCommand(lower)) {
            // The guest agent starts the first element as the program and passes the others as its
            // arguments, without a shell. The shell gets the whole command line as one argument, so
            // that quoting, pipes, "&&" and redirections work. ("--" before "-c" would make the
            // shell look for a script named "-c".)
            arguments.add("/bin/sh");
            arguments.add("-c");
            arguments.add(command);
            return arguments;
        } else if (lower.startsWith("powershell")) {
            // PowerShell does not accept a '--' separator (it causes parse errors).
            arguments.add(POWERSHELL_EXE);
            remainder = command.substring(lower.startsWith("powershell.exe") ? 14 : 10);
        } else if (lower.startsWith("cmd")) {
            arguments.add(CMD_EXE);
            remainder = command.substring(lower.startsWith("cmd.exe") ? 7 : 3);
            if (!remainder.trim().isEmpty()) {
                arguments.add("--");
            }
        } else {
            // QEMU guest agent format: ["cmd.exe", "--", "/c", "arg1", "arg2", ...]
            arguments.add(CMD_EXE);
            arguments.add("--");
            arguments.add("/c");
            remainder = sanitizeWindowsCommand(command);
        }
        remainder = remainder.trim();
        if (!remainder.isEmpty()) {
            for (String part : remainder.split("\\s+")) {
                arguments.add(part);
            }
        }
        return arguments;
    }

    /**
     * Executes a command in a virtual machine through the QEMU guest agent.
     *
     * @return the process id of the command, to be used with {@link #getGuestCommandStatus}
     */
    public String executeGuestCommand(String node, Integer vmid, String command)
            throws LoginException, ProxmoxException {
        if (command == null || command.trim().isEmpty()) {
            throw new ProxmoxException("No guest command given");
        }
        // Proxmox VE 8+ expects the command as a JSON array: {"command": ["cmd", "arg1", "arg2"]}
        JSONArray jsonCommand = new JSONArray();
        for (String argument : guestCommandArguments(command.trim())) {
            jsonCommand.put(argument);
        }
        JSONObject requestBody = new JSONObject();
        requestBody.put("command", jsonCommand);

        LOGGER.log(Level.FINE, "Executing guest command on VM {0}: {1}", new Object[] {vmid, jsonCommand});

        String url = qemuPath(node, vmid) + "/agent/exec";
        String json = requestBody.toString();
        JSONObject response = execute(url, () -> unirest.post(baseURL + url)
                        .header("Content-Type", "application/json")
                        .body(json))
                .getObject();
        if (!response.has("data") || response.isNull("data")) {
            throw new ProxmoxException("Proxmox returned no process id for the guest command: " + response);
        }

        // Depending on the Proxmox version the process id is the data itself or its "pid" attribute.
        Object data = response.get("data");
        if (data instanceof JSONObject && ((JSONObject) data).has("pid")) {
            data = ((JSONObject) data).get("pid");
        }
        if (data instanceof Number) {
            return String.valueOf(((Number) data).longValue());
        }
        return data.toString();
    }

    /**
     * @param pid the process id returned by {@link #executeGuestCommand}
     * @return the execution status of the command, including its output once it exited
     */
    public JSONObject getGuestCommandStatus(String node, Integer vmid, String pid)
            throws LoginException, ProxmoxException {
        if (pid == null || !pid.matches("\\d+")) {
            throw new ProxmoxException("Invalid guest process id: '" + pid + "'");
        }
        String url = qemuPath(node, vmid) + "/agent/exec-status";
        return dataObject(execute(url, () -> unirest.get(baseURL + url).queryString("pid", pid)), url);
    }

    /**
     * @return whether the QEMU guest agent of the virtual machine answers a ping
     */
    public boolean isGuestAgentAvailable(String node, Integer vmid) throws LoginException {
        try {
            postJSONResource(qemuPath(node, vmid) + "/agent/ping", "");
            return true;
        } catch (ProxmoxException | RuntimeException e) {
            LOGGER.log(Level.FINE, "Guest agent of virtual machine " + vmid + " is not available", e);
            return false;
        }
    }

    static String sanitizeWindowsCommand(String command) {
        if (command == null || command.trim().isEmpty()) {
            return command;
        }

        String sanitized = command.trim();

        // "dir c:\" and similar: a trailing backslash breaks the command line built by the guest agent
        if (sanitized.matches("^dir\\s+[a-zA-Z]:\\\\?$")) {
            sanitized = sanitized.replaceAll("\\\\+$", "");
        }

        // A single trailing backslash (not an escaped one) causes syntax errors as well
        if (sanitized.endsWith("\\") && !sanitized.endsWith("\\\\")) {
            sanitized = sanitized.substring(0, sanitized.length() - 1);
        }

        return sanitized;
    }

    @Override
    public void close() {
        unirest.shutDown();
    }
}
