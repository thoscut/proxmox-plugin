package org.jenkinsci.plugins.proxmox;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;

import hudson.model.Node;
import hudson.slaves.CloudRetentionStrategy;
import hudson.slaves.JNLPLauncher;
import hudson.slaves.RetentionStrategy;
import hudson.util.Secret;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Tests for the names of provisioned agents and for the instance caps of datacenters and templates.
 */
@WithJenkins
class ProvisioningCapacityTest {

    private static final String DESCRIPTION = "jenkins@pve - pve.example.com";

    private static Datacenter datacenter(JenkinsRule r, int instanceCap, ProxmoxCloudSlaveTemplate... templates) {
        // A legacy username counts as usable credentials, so no credential store is needed
        Datacenter datacenter =
                new Datacenter("pve.example.com", "jenkins", "pve", Secret.fromString("secret"), null, false);
        datacenter.setTemplates(List.of(templates));
        datacenter.setInstanceCap(instanceCap);
        r.jenkins.clouds.add(datacenter);
        return datacenter;
    }

    private static ProxmoxCloudSlaveTemplate template(String name, String labels, int instanceCap) {
        // A mutable list: Jenkins saves the cloud, and XStream cannot write Collections.emptyList()
        return new ProxmoxCloudSlaveTemplate(
                name, labels, "/home/jenkins", "1", "", "100", "base-snapshot", instanceCap, 30, 0, true, false, 0,
                new JNLPLauncher(), RetentionStrategy.NOOP, new ArrayList<>(), null, 60, false, false);
    }

    private static ProvisionedVirtualMachineSlave agent(String name, String datacenter, String templateName)
            throws Exception {
        ProvisionedVirtualMachineSlave agent = new ProvisionedVirtualMachineSlave(
                name,
                "Test agent",
                "/home/jenkins",
                "1",
                Node.Mode.NORMAL,
                "linux",
                new JNLPLauncher(),
                RetentionStrategy.NOOP,
                Collections.emptyList(),
                datacenter,
                "",
                100,
                "current",
                true,
                0);
        agent.setTemplateName(templateName);
        return agent;
    }

    @Test
    void template_names_become_valid_host_names(JenkinsRule r) {
        assertThat(ProxmoxCloudSlaveTemplate.dnsLabel("Ubuntu 24.04 Docker"), is("Ubuntu-24-04-Docker"));
        assertThat(ProxmoxCloudSlaveTemplate.dnsLabel("Build Agent - Java 17"), is("Build-Agent-Java-17"));
        assertThat(ProxmoxCloudSlaveTemplate.dnsLabel("_windows_"), is("windows"));
        assertThat(ProxmoxCloudSlaveTemplate.dnsLabel(" --- "), is("proxmox-agent"));
        assertThat(ProxmoxCloudSlaveTemplate.dnsLabel(null), is("proxmox-agent"));
        assertThat(ProxmoxCloudSlaveTemplate.dnsLabel("a".repeat(60)).length(), is(40));
    }

    @Test
    void agent_names_are_unique_valid_and_recognisable_by_the_cleanup(JenkinsRule r) {
        ProxmoxCloudSlaveTemplate template = template("Build Agent - Java 17", "linux", 0);
        String prefix = ProxmoxCloudSlaveTemplate.clonePrefix("Build Agent - Java 17", Datacenter.getJenkinsInstanceId());

        Set<String> names = new HashSet<>();
        for (int i = 0; i < 500; i++) {
            String name = template.newAgentName();
            assertThat(name, startsWith(prefix));
            assertThat(name + " is a host name", name.matches("[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?"), is(true));
            assertThat(name + " was generated twice", names.add(name), is(true));
        }
    }

    @Test
    void zero_means_no_limit(JenkinsRule r) {
        ProxmoxCloudSlaveTemplate template = template("t", "linux", 0);
        Datacenter datacenter = datacenter(r, 0, template);

        assertThat(datacenter.remainingCapacity(), is(Integer.MAX_VALUE));
        assertThat(template.remainingCapacity(), is(Integer.MAX_VALUE));
        assertThat(datacenter.canProvision(r.jenkins.getLabel("linux")), is(true));
    }

    @Test
    void caps_count_the_provisioned_agents_of_their_own_datacenter_and_template(JenkinsRule r) throws Exception {
        ProxmoxCloudSlaveTemplate template = template("t", "linux", 5);
        Datacenter datacenter = datacenter(r, 2, template);
        assertThat(datacenter.getDatacenterDescription(), is(DESCRIPTION));

        r.jenkins.addNode(agent("t-1", DESCRIPTION, "t"));
        r.jenkins.addNode(agent("other-1", "someone@pve - other.example.com", "t"));
        r.jenkins.addNode(agent("u-1", DESCRIPTION, "u"));

        assertThat(datacenter.getProvisionedAgentCount(), is(2));
        assertThat(datacenter.remainingCapacity(), is(0));
        assertThat(template.remainingCapacity(), is(3));
        assertThat(datacenter.canProvision(r.jenkins.getLabel("linux")), is(false));
        assertThat(datacenter.provision(r.jenkins.getLabel("linux"), 3).isEmpty(), is(true));
    }

    @Test
    void the_template_cap_stops_provisioning_even_if_the_datacenter_has_room(JenkinsRule r) throws Exception {
        ProxmoxCloudSlaveTemplate template = template("t", "linux", 1);
        Datacenter datacenter = datacenter(r, 10, template);
        r.jenkins.addNode(agent("t-1", DESCRIPTION, "t"));

        assertThat(template.remainingCapacity(), is(0));
        assertThat(datacenter.canProvision(r.jenkins.getLabel("linux")), is(false));
    }

    @Test
    void reserved_agents_count_until_they_are_released(JenkinsRule r) {
        ProxmoxCloudSlaveTemplate template = template("t", "linux", 3);

        template.reserve();
        template.reserve();
        assertThat(template.remainingCapacity(), is(1));
        template.release();
        assertThat(template.remainingCapacity(), is(2));
    }

    @Test
    void agents_of_older_versions_are_matched_by_their_name(JenkinsRule r) throws Exception {
        ProxmoxCloudSlaveTemplate template = template("ubuntu", "linux", 0);

        assertThat(template.isTemplateOf(agent("ubuntu-1700000000000", DESCRIPTION, null)), is(true));
        assertThat(template.isTemplateOf(agent("windows-1700000000000", DESCRIPTION, null)), is(false));
        assertThat(template.isTemplateOf(agent("anything", DESCRIPTION, "ubuntu")), is(true));
    }

    @Test
    void label_expressions_are_matched(JenkinsRule r) {
        ProxmoxCloudSlaveTemplate template = template("t", "linux docker", 0);

        assertThat(template.canProvision(Jenkins.get().getLabel("linux")), is(true));
        assertThat(template.canProvision(Jenkins.get().getLabel("linux&&docker")), is(true));
        assertThat(template.canProvision(Jenkins.get().getLabel("linux&&windows")), is(false));
        assertThat(template.canProvision(null), is(true));
    }

    @Test
    void agents_without_a_retention_strategy_are_removed_when_idle(JenkinsRule r) {
        ProxmoxCloudSlaveTemplate withStrategy = template("t", "linux", 0);
        assertThat(withStrategy.effectiveRetentionStrategy(), sameInstance(withStrategy.getRetentionStrategy()));

        ProxmoxCloudSlaveTemplate withoutStrategy = new ProxmoxCloudSlaveTemplate(
                "t", "linux", "/home/jenkins", "1", "", "100", "current", 0, 15, 0, true, false, 0,
                new JNLPLauncher(), null, new ArrayList<>(), null, 60, false, false);
        assertThat(withoutStrategy.effectiveRetentionStrategy(), instanceOf(CloudRetentionStrategy.class));
    }

    @Test
    void the_build_limit_and_template_are_saved_with_the_agent(JenkinsRule r) throws Exception {
        ProvisionedVirtualMachineSlave agent = agent("t-1", DESCRIPTION, "t");
        agent.setLimitedBuildsCount(3);
        agent.incrementBuildsExecuted();

        String xml = Jenkins.XSTREAM2.toXML(agent);
        assertThat(xml, containsString("<limitedBuildsCount>3</limitedBuildsCount>"));
        assertThat(xml, containsString("<buildsExecuted>1</buildsExecuted>"));
        assertThat(xml, containsString("<templateName>t</templateName>"));
    }
}
