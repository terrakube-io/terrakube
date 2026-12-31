package io.terrakube.api.plugin.scheduler.job.tcl;

import io.terrakube.api.plugin.vcs.VcsApiUrlValidator;
import io.terrakube.common.vcs.OriginScopedCredentialsProvider;
import org.eclipse.jgit.transport.URIish;
import io.terrakube.api.plugin.vcs.OAuthUnavailableException;
import io.terrakube.api.plugin.vcs.OAuthTokenReader;
import io.terrakube.api.plugin.metrics.JobOutcomeMetrics;
import io.terrakube.api.plugin.scheduler.job.tcl.model.*;
import io.terrakube.api.repository.JobRepository;
import io.terrakube.api.repository.StepRepository;
import io.terrakube.api.repository.TemplateRepository;
import io.terrakube.api.repository.VcsRepository;
import io.terrakube.api.rs.Organization;
import io.terrakube.api.rs.job.Job;
import io.terrakube.api.rs.job.JobStatus;
import io.terrakube.api.rs.job.step.Step;
import io.terrakube.api.rs.template.Template;
import io.terrakube.api.rs.vcs.Vcs;
import io.terrakube.api.rs.vcs.VcsConnectionType;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.Constructor;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.*;

@RequiredArgsConstructor
@Service
@Getter
@Slf4j
public class TclService {
    private final OAuthTokenReader tokens;

    private static final String IMPORT_DIRECTORY = "%s/.terraform-spring-boot/importCommands/%s";

    private final JobRepository jobRepository;
    private final JobOutcomeMetrics outcomes;
    private final StepRepository stepRepository;
    private final TemplateRepository templateRepository;
    private final VcsRepository vcsRepository;

    @Transactional
    public Job initJobConfiguration(Job job) {
        log.info("InitialJobSetup {}", job.getId());

        // Acquire a row lock on the job before deciding whether it needs steps. Without this,
        // two overlapping Quartz firings for the same job can both see an empty step list before
        // either commits and both create the template's steps, duplicating every step - see
        // JobRepository.lockForUpdate for the full race description.
        jobRepository.lockForUpdate(job.getId());

        if (stepRepository.findByJobId(job.getId()).isEmpty()) {

            FlowConfig flowConfig = null;
            if (job.getTemplateReference() != null) {
                String tcl = getTemplateTcl(job.getTemplateReference(), job);
                if (tcl == null) {
                    log.error("Template {} not found or does not belong to job organization for job {}", job.getTemplateReference(), job.getId());
                    JobStatus before = job.getStatus();
                    job.setStatus(JobStatus.failed);
                    Job saved = jobRepository.save(job);
                    outcomes.afterWrite(job, before);
                    return saved;
                }
                job.setTcl(tcl);
                jobRepository.save(job);
                flowConfig = getFlowConfig(tcl);
            } else {
                flowConfig = getFlowConfig(job.getTcl());
            }
            log.debug("Custom Job Setup: \n {}", flowConfig.toString());

            // Sequential on purpose: these save() calls must participate in this method's
            // transaction. parallelStream() would run them on ForkJoinPool worker threads that
            // don't carry the transactional/EntityManager context, so writes could silently
            // escape the surrounding @Transactional boundary (and the lock above).
            flowConfig.getFlow().stream().forEach(flow -> {
                log.info("Creating step: {}", flow.toString());
                Step newStep = new Step();
                newStep.setStatus(JobStatus.pending);
                newStep.setStepNumber(flow.getStep());
                if (flow.getName() != null) {
                    newStep.setName(flow.getName());
                } else {
                    newStep.setName("Running Step" + flow.getStep());
                }
                log.info("Step name {}", newStep.getName());
                Job parentJob = jobRepository.getReferenceById(job.getId());
                newStep.setJob(parentJob);
                newStep = stepRepository.save(newStep);
                log.info("Parent {} Step created {}", newStep.getJob().getId(), newStep.getId());
            });
            return jobRepository.getReferenceById(job.getId());
        } else
            return job;
    }

    public static FlowConfig parseFlowConfig(String tcl) {
        Yaml yaml = new Yaml(new Constructor(FlowConfig.class, new LoaderOptions()));
        return yaml.load(new String(Base64.getDecoder().decode(tcl)));
    }

    public static boolean hasPrecedingApplyOrDestroy(Job job, Flow currentFlow) {
        if (job == null || currentFlow == null || job.getTcl() == null || job.getTcl().isBlank()) {
            return false;
        }
        try {
            FlowConfig flowConfig = parseFlowConfig(job.getTcl());
            if (flowConfig == null || flowConfig.getFlow() == null) {
                return false;
            }
            String applyName = FlowType.terraformApply.name();
            String destroyName = FlowType.terraformDestroy.name();
            return flowConfig.getFlow().stream()
                    .anyMatch(other -> other.getStep() < currentFlow.getStep()
                            && (applyName.equals(other.getType()) || destroyName.equals(other.getType())));
        } catch (Exception e) {
            log.warn("Error inspecting TCL flow for job {} step {}: {}", job.getId(), currentFlow.getStep(),
                    e.getMessage());
            return false;
        }
    }

    private FlowConfig getFlowConfig(String tcl) {
        FlowConfig flowConfig = null;
        try {
            flowConfig = parseFlowConfig(tcl);
            // Log at DEBUG to avoid keyword-based monitors (e.g. Datadog, CloudWatch, Loki)
            // flagging the FlowConfig toString() output (which contains "error=null" field text)
            // as ERROR-level events in healthy runs. See: https://github.com/terrakube-io/terrakube/issues/3544
            log.debug("FlowConfig: \n {}", flowConfig);

            if (flowConfig.getFlow().isEmpty()) {
                log.error("Exception parsing yaml: template with no flows");
                return setErrorFlowYaml("Yaml Template does not have any flow");
            }
        } catch (Exception ex) {
            log.error("Exception parsing yaml: {}", ex.getMessage());
            flowConfig = setErrorFlowYaml(ex.getMessage());
        }
        return flowConfig;
    }

    private FlowConfig setErrorFlowYaml(String message) {
        FlowConfig flowConfig = new FlowConfig();
        List<Flow> flowList = new ArrayList();
        Flow errorFlow = new Flow();
        errorFlow.setType(FlowType.yamlError.toString());
        errorFlow.setStep(100);
        errorFlow.setError(message);
        errorFlow.setName("Template Yaml Error, check API logs");
        flowList.add(errorFlow);
        flowConfig.setFlow(flowList);

        return flowConfig;
    }

    // Import resolution happens before the scheduler receives the flow. Keep the exact
    // pending step so a concurrent change cannot redirect the failure to a later step.
    public static final class ImportTokenException extends RuntimeException {
        public final String stepId;

        public ImportTokenException(String stepId, OAuthUnavailableException cause) {
            super(cause);
            this.stepId = stepId;
        }

        @Override
        public synchronized OAuthUnavailableException getCause() {
            return (OAuthUnavailableException) super.getCause();
        }
    }

    public Flow getNextFlow(Job job) {
        TreeMap<Integer, Step> map = getPendingSteps(job);

        if (!map.isEmpty()) {
            log.info("Next Command: {}", map.firstKey());

            Optional<Flow> nextFlow = getFlowConfig(job.getTcl())
                    .getFlow()
                    .stream()
                    .filter(flow -> flow.getStep() == map.firstKey())
                    .findFirst();

            if (nextFlow.isPresent()) {
                Flow finalFlow = nextFlow.get();
                log.info("Checking import commands in YAML");
                ImportCommands importCommands = finalFlow.getImportCommands();
                if (importCommands != null) {
                    log.info("Import commands from {} branch {} folder {} VcsId {}", importCommands.getRepository(), importCommands.getBranch(), importCommands.getFolder().split(",")[0], importCommands.getVcsId());
                    try {
                        finalFlow.setCommands(importCommands(job.getOrganization(), importCommands.getRepository(), importCommands.getBranch(), importCommands.getFolder().split(",")[0], importCommands.getVcsId()));
                    } catch (OAuthUnavailableException e) {
                        throw new ImportTokenException(map.firstEntry().getValue().getId().toString(), e);
                    }
                }

                return finalFlow;

            } else {
                return null;
            }
        } else
            return null;
    }

    private List<Command> importCommands(Organization organization, String repository, String branch, String folder, String vcsId) {
        List<Command> commands = new ArrayList<>();
        try {
            // Resolve credentials before allocating a checkout directory on every retry.
            CredentialsProvider credentials = vcsId == null || vcsId.isEmpty()
                    ? null : setupImportCredentials(organization, vcsId, repository);
            File importFolder = generateImportFolder();
            log.info("Get commands text");
            String commandsText = getCommandList(repository, branch, folder, importFolder, credentials);

            log.info("Parsing yaml file");
            Yaml yaml = new Yaml(new Constructor(CommandConfig.class, new LoaderOptions()));
            CommandConfig temp = yaml.load(commandsText);

            commands = temp.getCommands();

            log.info("Importing commands \n{}\n", commandsText);

            log.info("Cleaning temp directory");
            FileUtils.cleanDirectory(importFolder);
        } catch (IOException e) {
            log.error(e.getMessage());
        }
        return commands;
    }

    private String getCommandList(String repository, String branch, String folder, File folderImport, CredentialsProvider credentials) {
        String commandList = "";
        try {

            log.info("Cloning template import repository");
            if (credentials != null) {
                Git.cloneRepository()
                        .setURI(repository)
                        .setDirectory(folderImport)
                        .setBranch(branch)
                        .setCredentialsProvider(credentials)
                        .call();
            } else {
                log.info("Importing from public repository");
                Git.cloneRepository()
                        .setURI(repository)
                        .setDirectory(folderImport)
                        .setBranch(branch)
                        .call();
            }
            File importData = null;
            if (folder.equals("/")) {
                importData = new File(String.format("%s/commands.yaml", folderImport.getCanonicalPath()));
            } else {
                importData = new File(String.format("%s/%s/commands.yaml", folderImport.getCanonicalPath(), folder));
            }

            log.info("Reading commands.yaml file");
            commandList = FileUtils.readFileToString(importData, Charset.defaultCharset());
        } catch (IOException | GitAPIException e) {
            log.error(e.getMessage());
        }
        return commandList;
    }

    private CredentialsProvider setupImportCredentials(Organization organization, String vcsId, String repository) {
        CredentialsProvider importCredentialProvider = null;
        Vcs vcs = vcsRepository.findById(UUID.fromString(vcsId)).orElse(null);
        if (vcs == null || organization == null || organization.getId() == null
                || vcs.getOrganization() == null || !organization.getId().equals(vcs.getOrganization().getId())) {
            log.error("VCS {} for template import does not belong to job organization {}",
                    vcsId, organization != null ? organization.getId() : "null");
            throw new IllegalStateException("VCS for template import does not belong to the job organization");
        }
        if (!VcsApiUrlValidator.isAllowedGitSource(vcs, repository)) {
            throw new IllegalStateException("Import repository does not match the VCS connection origin");
        }
        log.info("Import using VCS id: {}", vcs.getId());
        switch (vcs.getVcsType().toString()) {
            case "GITHUB":
                if (vcs.getConnectionType().equals(VcsConnectionType.OAUTH)) {
                    importCredentialProvider = new UsernamePasswordCredentialsProvider(vcs.getAccessToken(), "");
                } else {
                    importCredentialProvider = new UsernamePasswordCredentialsProvider("x-access-token", vcs.getAccessToken());
                }
                break;
            case "AZURE_DEVOPS", "AZURE_SP_MI":
                importCredentialProvider = new UsernamePasswordCredentialsProvider("dummy", tokens.accessToken(vcs));
                break;
            case "GITLAB":
                importCredentialProvider = new UsernamePasswordCredentialsProvider("oauth2", tokens.accessToken(vcs));
                break;
            case "BITBUCKET":
                importCredentialProvider = new UsernamePasswordCredentialsProvider("x-token-auth", tokens.accessToken(vcs));
                break;
            default:
                importCredentialProvider = null;
                break;
        }
        try {
            return importCredentialProvider == null ? null
                    : new OriginScopedCredentialsProvider(importCredentialProvider, new URIish(repository));
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException("Invalid import repository URL", e);
        }
    }

    private File generateImportFolder() {
        log.info("Creating import folder");
        String importCommandFolder = String.format(IMPORT_DIRECTORY, FileUtils.getUserDirectoryPath(), UUID.randomUUID());
        File importFolder = new File(importCommandFolder);
        try {
            if (!importFolder.exists()) {
                log.info("Creating new import folder for {}", importCommandFolder);
                FileUtils.forceMkdir(importFolder);
            } else {
                FileUtils.cleanDirectory(importFolder);
            }
        } catch (IOException e) {
            log.error(e.getMessage());
        }
        return importFolder;
    }

    private TreeMap<Integer, Step> getPendingSteps(Job job) {
        final TreeMap<Integer, Step> map = new TreeMap<>();
        stepRepository.findByJobId(job.getId())
                .stream()
                .filter(step -> step.getStatus().equals(JobStatus.pending))
                .forEach(step -> map.put(Integer.valueOf(step.getStepNumber()), step));
        log.info("Pending steps {}", map.size());
        return map;
    }

    public String getCurrentStepId(Job job) {
        return getPendingSteps(job).firstEntry().getValue().getId().toString();
    }

    /**
     * Unscoped template resolution overload. Reserved for internal callers (e.g. isTemplatePlanOnly)
     * where template organization ownership has already been verified at job creation or initialization time.
     */
    private String getTemplateTcl(String templateId) {
        return getTemplateTcl(templateId, null);
    }

    private String getTemplateTcl(String templateId, Job job) {
        // findById (not getReferenceById): isTemplatePlanOnly is called from ScheduleJob's
        // doRunExecution path, which runs with no open Hibernate session - a lazy
        // getReferenceById proxy would throw "no session" the moment getTcl() is read.
        Optional<Template> templateOpt = templateRepository.findById(UUID.fromString(templateId));
        if (templateOpt.isEmpty()) {
            return null;
        }
        Template template = templateOpt.get();
        if (job != null) {
            UUID expectedOrgId = null;
            if (job.getWorkspace() != null && job.getWorkspace().getOrganization() != null) {
                expectedOrgId = job.getWorkspace().getOrganization().getId();
            } else if (job.getOrganization() != null) {
                expectedOrgId = job.getOrganization().getId();
            }
            if (expectedOrgId != null) {
                if (template.getOrganization() == null || !expectedOrgId.equals(template.getOrganization().getId())) {
                    log.error("Security violation: job {} in organization {} attempted to resolve template {} belonging to organization {}",
                            job.getId(), expectedOrgId, templateId,
                            template.getOrganization() != null ? template.getOrganization().getId() : "null");
                    return null;
                }
            }
        }
        return template.getTcl();
    }

    public String getFlowTypeForStep(Job job, int stepNumber) {
        if (job.getTcl() == null || job.getTcl().isEmpty()) {
            return null;
        }
        try {
            FlowConfig flowConfig = getFlowConfig(job.getTcl());
            if (flowConfig == null || flowConfig.getFlow() == null) {
                return null;
            }
            return flowConfig.getFlow().stream()
                    .filter(flow -> flow.getStep() == stepNumber)
                    .map(Flow::getType)
                    .findFirst()
                    .orElse(null);
        } catch (Exception e) {
            log.warn("Error getting flow type for job {} step {}: {}", job.getId(), stepNumber, e.getMessage());
            return null;
        }
    }

    /**
     * True when every step of the flow a run executed is a plain plan, so its plan says whether the workspace has
     * drifted. A plan of a destroy lists every resource as a delete, so a flow with one is not a check of drift, and
     * the flow stored on the run is read, not the template, because the template can be edited or deleted meanwhile.
     */
    public static boolean isDriftCheckFlow(String tcl) {
        if (tcl == null || tcl.isBlank()) {
            return false;
        }
        try {
            FlowConfig flowConfig = parseFlowConfig(tcl);
            return flowConfig != null && flowConfig.getFlow() != null && !flowConfig.getFlow().isEmpty()
                    && flowConfig.getFlow().stream()
                            .allMatch(flow -> FlowType.terraformPlan.toString().equals(flow.getType()));
        } catch (Exception e) {
            log.warn("Could not read the flow of a run to see if it is a drift check: {}", e.getMessage());
            return false;
        }
    }

    public boolean isTemplatePlanOnly(String templateId) {
        if (templateId == null || templateId.isEmpty()) {
            return false;
        }
        try {
            String tcl = getTemplateTcl(templateId);
            FlowConfig flowConfig = getFlowConfig(tcl);

            if (flowConfig == null || flowConfig.getFlow() == null || flowConfig.getFlow().isEmpty()) {
                return false;
            }

            for (Flow flow : flowConfig.getFlow()) {
                String flowType = flow.getType();
                if (flowType == null) {
                    return false;
                }
                if (!flowType.equals(FlowType.terraformPlan.toString())
                        && !flowType.equals(FlowType.terraformPlanDestroy.toString())) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("Error checking if template {} is plan-only: {}", templateId, e.getMessage());
            return false;
        }
    }

    /** How a run of a template can destroy. */
    public enum Destroys {
        /** No step destroys. A plan of a destroy does not count. */
        NO,
        /** A step destroys, but an approval step comes first, so someone who may approve has to let it through. */
        AFTER_APPROVAL,
        /** A step destroys with no approval before it, or the template cannot be read. */
        WITHOUT_APPROVAL
    }

    /**
     * Whether a run of this template destroys, and whether an approval comes first. A step destroys when it is a
     * destroy, or when it is an apply that follows a plan of a destroy (the shape of the built-in destroy template of
     * the Terraform CLI). A template that cannot be read counts as one that destroys without approval, because the
     * answer decides who may start it. A job with no template reference has nothing to run, so it destroys nothing.
     */
    public Destroys templateDestroys(String templateId) {
        // A job a user creates through the API has no flow of its own (Job.tcl is not exposed), so without a template
        // the scheduler has nothing to run: it runs the error flow. Jobs with an inline flow come from services.
        if (templateId == null || templateId.isBlank()) {
            return Destroys.NO;
        }
        List<Flow> flows = orderedFlows(templateId);
        if (flows == null) {
            return Destroys.WITHOUT_APPROVAL;
        }
        boolean approved = false;
        boolean destroyPlanned = false;
        boolean destroys = false;
        for (Flow flow : flows) {
            String type = flow.getType();
            if (type == null) {
                return Destroys.WITHOUT_APPROVAL;
            }
            if (type.equals(FlowType.approval.toString())) {
                approved = true;
            } else if (type.equals(FlowType.terraformPlanDestroy.toString())) {
                destroyPlanned = true;
            } else if (type.equals(FlowType.terraformDestroy.toString())
                    || (type.equals(FlowType.terraformApply.toString()) && destroyPlanned)) {
                if (!approved) {
                    return Destroys.WITHOUT_APPROVAL;
                }
                destroys = true;
            }
        }
        return destroys ? Destroys.AFTER_APPROVAL : Destroys.NO;
    }

    /**
     * Whether a run of this template applies (not destroys) with no approval step in front of the apply. A template that
     * cannot be read counts as one that does, because the answer decides who may start it.
     */
    public boolean appliesWithoutApproval(String templateId) {
        // See templateDestroys: a job without a template has nothing to run.
        if (templateId == null || templateId.isBlank()) {
            return false;
        }
        List<Flow> flows = orderedFlows(templateId);
        if (flows == null) {
            return true;
        }
        boolean approved = false;
        boolean destroyPlanned = false;
        for (Flow flow : flows) {
            String type = flow.getType();
            if (type == null) {
                return true;
            }
            if (type.equals(FlowType.approval.toString())) {
                approved = true;
            } else if (type.equals(FlowType.terraformPlanDestroy.toString())) {
                destroyPlanned = true;
            } else if (type.equals(FlowType.terraformApply.toString()) && !destroyPlanned && !approved) {
                return true;
            }
        }
        return false;
    }

    /** Only a fresh plan, optional policy/team gates and one apply may run unattended. */
    public static boolean isValidAutoRemediateFlow(String tcl, boolean requireApprovalTeam) {
        try {
            List<Flow> steps = parseFlowConfig(tcl).getFlow().stream()
                    .sorted(Comparator.comparingInt(Flow::getStep)).toList();
            return validRemediationSteps(steps, requireApprovalTeam);
        } catch (RuntimeException _) {
            // A malformed template must never authorize an unattended job.
            return false;
        }
    }

    private static boolean validRemediationSteps(List<Flow> steps, boolean requireApprovalTeam) {
        if (steps.size() < 2 || FlowType.valueOf(steps.getFirst().getType()) != FlowType.terraformPlan
                || FlowType.valueOf(steps.getLast().getType()) != FlowType.terraformApply) {
            return false;
        }
        int previous = Integer.MIN_VALUE;
        for (Flow flow : steps) {
            if (flow.getStep() <= previous || flow.isIgnoreError()) {
                return false;
            }
            previous = flow.getStep();
        }
        return validRemediationGates(steps.subList(1, steps.size() - 1), requireApprovalTeam);
    }

    private static boolean validRemediationGates(List<Flow> gates, boolean requireApprovalTeam) {
        boolean approved = false;
        for (Flow flow : gates) {
            FlowType type = FlowType.valueOf(flow.getType());
            if (type == FlowType.approval && flow.getTeam() != null && !flow.getTeam().isBlank()) {
                approved = true;
            } else if (type != FlowType.policyEvaluation || approved) {
                return false;
            }
        }
        return !requireApprovalTeam || approved;
    }

    /** The steps of a template by step number, or null when the template cannot be read. */
    private List<Flow> orderedFlows(String templateId) {
        try {
            String tcl = getTemplateTcl(templateId);
            FlowConfig flowConfig = tcl == null || tcl.isBlank() ? null : getFlowConfig(tcl);
            if (flowConfig == null || flowConfig.getFlow() == null) {
                return null;
            }
            return flowConfig.getFlow().stream().sorted(Comparator.comparingInt(Flow::getStep)).toList();
        } catch (Exception e) {
            log.warn("Error reading the steps of template {}: {}", templateId, e.getMessage());
            return null;
        }
    }

    public boolean isCliTemplate(String templateReference) {
        try {
            Optional<Template> template = templateRepository.findById(UUID.fromString(templateReference));

            if (template.isPresent()) {
                Template temp = template.get();
                return temp.getName().equals("Terraform-Plan/Apply-Cli") || temp.getName().equals("Terraform-Plan/Destroy-Cli");
            }
            else return false;
        } catch(Exception e) {
            log.warn("Error checking if template {} is cli: {}", templateReference, e.getMessage());
        }

        return false;
    }
}
