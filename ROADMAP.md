# Roadmap

Findings from the expert reviews that are worth doing but too large or too risky for a
bug-fix pull request. Ordered roughly by value; the size in brackets is a rough estimate.
Items that were done are listed at the end, so later reviews do not report them again.

## Robustness

- **User-chosen cloud name, then a stable datacenter reference for agents.** The cloud name
  is derived from the hostname and the credential, so it changes with the credential, the name
  typed in "New cloud" is ignored (core logs "should be updated to support user provided name"),
  and the cloud URL and the Configuration as Code export move. Add `name` to the constructor and
  the form (falling back to the derived name for old configurations), then let agents refer to
  the cloud by name and migrate the `user@realm - hostname` reference in `readResolve`. Until
  then the hostname fallback in `Datacenter.findByDescription` covers the common cases. (M)
- **Typed exceptions for configuration and authentication errors.** `IllegalStateException`
  signals a missing credential or datacenter and `LoginException` an authentication failure, so
  callers catch `RuntimeException` and `IllegalStateException` broadly, and a failing credentials
  provider breaks the Clouds page. Introduce `ProxmoxConfigurationException` and
  `ProxmoxAuthException extends ProxmoxException` and catch only those. (S; dropping
  `LoginException` from `Connector` is a 1.0 API change)
- **Dropdown errors are swallowed.** When loading nodes, VMs or snapshots fails, the dropdowns
  stay empty and the cause is only in the Jenkins log. Once the `Datacenter` methods propagate a
  typed exception, show an `[Error: ...]` entry instead. (S, after the item above)
- **Refresh credentials on change.** Resolved credentials are cached for a minute. A
  `SaveableListener` on the credentials store could invalidate the cache immediately. (S)
- **Explicit "wait for agent" option.** The launcher waits for an inbound agent for the
  configured period (default 300 s) and sleeps the period for other launchers even when the
  snapshot is `current` and the VM was already running. A dedicated option, separate from the
  boot delay for SSH agents, and skipping the wait when the VM was untouched would make the
  behaviour explicit. (S)
- **Shutting down VMs on Jenkins restart.** With "After connect", every disconnect, including a
  controller restart (`Jenkins.isTerminating()`), shuts the VM down. An option to skip the
  shutdown on restart would keep agents warm. (S)

## Provisioning (review round 6)

- **Allocate VM ids with `cluster/nextid` and retry.** `getNextAvailableVmId` picks an id from
  1000–9000 based on the clock and locks on an interned string of the node name. Ids are not
  reserved until the clone task starts, so two templates, two Jenkins instances or a person in
  the Proxmox UI can take the same id. Ask Proxmox for `cluster/nextid`, and retry the clone with
  a new id when Proxmox reports that the id exists. (S)
- **A stable Jenkins id for clone names.** The id in clone names is a hash of the Jenkins URL;
  without a URL it depends on the Jenkins version. Changing the URL or upgrading Jenkins without
  a URL hides all existing clones from the orphan cleanup. Store a random id in the global
  configuration on first use (keeping the URL hash for existing installations). (S)
- **Back off after repeated provisioning failures.** A failing post-clone command or start now
  fails the provisioning and deletes the clone, and Jenkins retries at once. With a broken
  template this clones and deletes in a loop. Pause a template for a growing interval after
  consecutive failures and show that on the cloud page. (S/M)
- **Clone a template in parallel.** `cloneVmFromTemplate` serialises clones of the same template
  VM with a JVM lock. Proxmox can clone a *template* several times at once; only clones of a
  plain VM need the lock. Lock only when the source is not a template. (S)
- **Dropdowns of a datacenter that is not saved yet.** The template dropdowns now ask the
  datacenter whose hostname and credential the form shows, but a datacenter that was not saved
  yet is not found, and the dropdowns fall back to all datacenters. Build a temporary connector
  from the form values instead. (S)
- **Windows guest commands.** Linux commands now run as one command line through `/bin/sh -c`.
  Windows commands are still split at spaces (quotes are lost) and get a `--` between `cmd.exe`
  and `/c`. Verify on a Windows VM and pass the command line to `cmd.exe /c` and
  `powershell -Command` as one argument. (S, needs a Windows test VM)
- **Unique template names.** Agents, clones and the instance cap are tied to the template name.
  Two templates with the same name share their count and their clones. Validate uniqueness when
  the cloud is saved. (S)

## Usability, trust and learning (review round 6)

- **Show errors where people look.** Provisioning errors, a missing credential or an unreachable
  datacenter are only in the Jenkins log. People who see "Waiting for next available executor"
  for minutes have no hint why. Show the last error per template on the cloud page and raise an
  administrative monitor after repeated failures. (M)
- **Status page in Jenkins' design.** The cloud status uses emoji, inline styles and monospace
  text, and the health check recognises its result by searching the text for an emoji. Use the
  Jenkins design library (`l:icon`, status symbols, tables) and return a structured result. (S/M)
- **Getting-started guide.** From a Proxmox VM with cloud-init and the QEMU guest agent, via
  converting it to a template and creating a least-privilege role and token with `pveum`, to the
  first provisioned agent. Include a Configuration as Code example with templates (the README
  only shows the datacenter and a static agent), tested by `ConfigurationAsCodeTest`. (S)
- **Shorter help texts, translated.** Several help texts were long lists of "recommendations"
  that did not match the behaviour (fixed in round 6). Keep help to what a field does, its
  default and one example, and move the texts to `Messages.properties` with a German
  translation (see "Internationalisation"). (M)
- **Remaining "slave" names.** The UI now says "agent", but class names such as
  `ProxmoxCloudSlaveTemplate` and `VirtualMachineSlave` appear in `config.xml`, Configuration as
  Code exports and logs. Rename with XStream aliases and `@Symbol`s that keep old files
  loadable. (M, together with "Single owner for the agent's Proxmox settings")

## Features

- **LXC containers.** Only QEMU VMs are supported; the `nodes/{node}/lxc` endpoints offer the
  same start/stop/snapshot operations. (M)
## Code health

- **Single owner for the agent's Proxmox settings.** `VirtualMachineSlave` stores a copy of
  every launcher field and calls a `Slave` constructor deprecated since 2.184. Use
  `Slave(String, String, ComputerLauncher)` with `@DataBoundSetter`s, let the slave's getters
  delegate to `VirtualMachineLauncher`, and migrate the old fields in `readResolve`. Extend the
  Configuration as Code tests for the new constructor shape. (M)
- **Reuse the core agent form.** `configure-entries.jelly` copies the node fields from core
  (`DumbSlave`). Use `f:dropdownDescriptorSelector` for the delegate launcher with descriptors
  from `DelegatingComputerLauncher.DescriptorImpl.applicableDescriptors` (the launcher
  descriptor should extend that class), and include the core page where possible. (S/M, after
  the item above)
- **A `TaskStatus` value type instead of Unirest's `JSONObject`.** `VirtualMachineLauncher`
  imports `kong.unirest.json.JSONObject` for task results. A small value type in `pve2api`
  keeps the HTTP library inside `Connector`. (S, prerequisite for the next item)
- **Replace Unirest 3.x.** It is in maintenance and bundles Apache HttpClient 4. Use the JDK
  `java.net.http.HttpClient` or the `apache-httpcomponents-client-5-api` plugin. (M)
- **Provisioning tests against the fake server.** `ConnectorHttpTest` covers the connector
  against a local HTTP stub. The provisioning path on top of it (clone, start, guest agent,
  post-clone command, agent) and its failure cleanup are only tested in parts. Reuse the stub
  for an end-to-end test of `ProxmoxCloudSlaveTemplate.provision`, including a failing
  post-clone command that must delete the clone. (M)
- **Mark internals `@Restricted(NoExternalUse.class)`.** The `pve2api` package, `ConnectorPool`,
  `VirtualMachineLauncher.findDatacenterInstance` and `VirtualMachineSlave.getDelegateLauncher`
  are public only because other packages or Jelly need them. A `package-info.java` and two
  annotations document that they are not API. (S)
- **Internationalisation.** Display names and validation messages are hard-coded; move them to
  `Messages.properties`. (S/M)

## 1.0

- **Treat a missing `startVM` as true.** Old configurations and YAML that omits `startVM` have
  no value and are treated as `false`, while the UI default is `true`. (Configuration as Code
  does export `startVM: false`, because it is a constructor parameter.) The README documents
  `false`, so change the semantics only with a release note. (S)
- **Remove deprecated API.** The 5-argument `Datacenter` constructor,
  `VirtualMachineLauncher.getDelegate()`, the legacy `delegate`/`WAIT_TIME_MS` fields, the
  username/password `Connector` constructors and the `LoginException` on `Connector` only exist
  for old `config.xml` files and tests. (S)

## Done

- Node-independent VM lookup through `cluster/resources`; the node is optional (November 2026).
- Agents provisioned on demand from templates (cloud provisioning), as a separate agent class
  that Configuration as Code does not export (November 2026).
- Connector tests against a local HTTP stub (November 2026).
- Review round 6 (December 2026): guest commands on Linux run through `/bin/sh -c` as one
  command line (before, every Linux command failed); unique clone names that are valid host
  names and contain the Jenkins id, so the orphan cleanup finds them; instance caps where `0`
  means no limit, that count only provisioned agents and agents being provisioned, and that
  respect the template cap when planning; clones are deleted when provisioning fails; a failing
  post-clone command fails the provisioning; the build limit survives a restart; "Max idle
  minutes" applies when no retention strategy is selected; label expressions match templates;
  template dropdowns and the status check use their own datacenter; help texts corrected; the
  template VM fields are no longer hidden under "Advanced"; unused help files removed.
