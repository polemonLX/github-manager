package com.polemon.github_manager.service;

import com.polemon.api_lib.log.LogSafe;
import com.polemon.api_lib.persistence.exception.PersistenceException;
import com.polemon.github_manager.client.GitHubClient;
import com.polemon.github_manager.exceptions.InvalidWorkflowException;
import com.polemon.github_manager.model.domain.InternalWorkflowActiveDomain;
import com.polemon.github_manager.model.domain.InternalWorkflowActiveDomain.WorkflowStatus;
import com.polemon.github_manager.model.domain.InternalWorkflowStageActiveDomain;
import com.polemon.github_manager.model.domain.InternalWorkflowStageActiveDomain.StageStatus;
import com.polemon.github_manager.model.domain.RepositoryDomain;
import com.polemon.github_manager.model.dto.*;
import com.polemon.github_manager.model.dto.api.CreateBranchAPI;
import com.polemon.github_manager.model.dto.api.FileContentAPI;
import com.polemon.github_manager.model.dto.api.MergeAPI;
import com.polemon.github_manager.model.dto.api.RateLimitAPI;
import com.polemon.github_manager.model.dto.api.WorkflowRunAPI;
import com.polemon.github_manager.model.entity.InternalWorkflowEntity;
import com.polemon.github_manager.model.entity.InternalWorkflowStageEntity;
import com.polemon.github_manager.repository.WorkflowRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Service class for managing each user's internal workflows.
 * This service provides methods to retrieve and persist internal workflows,
 * delegating storage to the {@link WorkflowRepository}, and runs them with the
 * GitHub token of the user who started them.
 *
 * <p>A run goes through its stages in groups (see
 * {@link InternalWorkflowActiveDomain}): commits are made right away, and
 * pipelines are dispatched and then followed on GitHub until their runs
 * complete. Following a run costs API calls from the user's 5000 per hour, so
 * GitHub is asked at most once per {@code github-manager.workflow.poll-interval}
 * (30 s by default, about 120 calls per hour per pipeline), and only once per
 * {@code slow-poll-interval} when fewer than {@code low-rate-limit} calls are
 * left. The last run of each workflow stays listed, ended or not, until it is
 * started again or dismissed.
 */
@Service
@Slf4j
public class WorkflowService {

    /**
     * Ref used when dispatching a pipeline whose stage does not specify a target branch.
     */
    private static final String DEFAULT_BRANCH = "main";

    /**
     * Default file acted on by a Maven version bump when the stage does not specify one.
     */
    private static final String DEFAULT_POM_PATH = "pom.xml";

    /**
     * Matches a three-part Maven version tag, capturing major, minor, patch and
     * any qualifier suffix (e.g. {@code -SNAPSHOT}).
     */
    private static final Pattern MAVEN_VERSION_PATTERN =
            Pattern.compile("<version>\\s*(\\d+)\\.(\\d+)\\.(\\d+)([^<]*)</version>");

    /**
     * How much earlier than the dispatch a run may say it was created, since
     * GitHub's clock and ours differ slightly.
     */
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(10);

    /**
     * Seconds a stage waits, or between its checks on GitHub, when it doesn't say.
     */
    static final int DEFAULT_WAIT_SECONDS = 30;

    /**
     * Fewest seconds a stage may wait, or between its checks on GitHub.
     */
    static final int MIN_WAIT_SECONDS = 5;

    /**
     * Most seconds a stage may wait, or between its checks on GitHub.
     */
    static final int MAX_WAIT_SECONDS = 3600;

    /**
     * Checks in a row with no active run before a branch counts as idle: GitHub
     * takes a few seconds to list the run a push creates, and a pipeline that
     * commits starts another one.
     */
    private static final int IDLE_CHECKS = 2;

    /**
     * Format of the run times shown on the dashboard.
     */
    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("HH:mm:ss dd/MM/yyyy").withZone(ZoneId.systemDefault());

    /**
     * Store for persisting and retrieving internal workflows.
     */
    private final WorkflowRepository workflowRepository;

    /**
     * Client for the GitHub API calls performed by workflow stages
     * (commits, pipeline dispatches and following their runs).
     */
    private final GitHubClient gitHubClient;

    /**
     * Service used to retrieve each user's GitHub token for API calls.
     */
    private final AuthService authService;

    /**
     * How often GitHub is asked about the pipelines being followed.
     */
    private final Pacing pacing;

    /**
     * Runs each workflow on its own thread.
     */
    private final Executor executor;

    /**
     * Waits between the checks on GitHub.
     */
    private final Sleeper sleeper;

    /**
     * Tells the time, for the stage and run instants.
     */
    private final Clock clock;

    /**
     * The last run of each workflow per user id, keyed by workflow name, in
     * start order.
     */
    private final Map<String, Map<String, Worker>> internalWorkflowActiveDomainMap;

    @Autowired
    public WorkflowService(WorkflowRepository workflowRepository, GitHubClient gitHubClient, AuthService authService,
                           @Value("${github-manager.workflow.first-check:10s}") Duration firstCheck,
                           @Value("${github-manager.workflow.poll-interval:30s}") Duration pollInterval,
                           @Value("${github-manager.workflow.slow-poll-interval:2m}") Duration slowPollInterval,
                           @Value("${github-manager.workflow.low-rate-limit:500}") int lowRateLimit,
                           @Value("${github-manager.workflow.run-lookup-timeout:5m}") Duration runLookupTimeout,
                           @Value("${github-manager.workflow.wait-timeout:1h}") Duration waitTimeout) {
        this(workflowRepository, gitHubClient, authService,
                new Pacing(firstCheck, pollInterval, slowPollInterval, lowRateLimit, runLookupTimeout, waitTimeout),
                task -> Thread.ofVirtual().name("workflow").start(task), Thread::sleep, Clock.systemUTC());
    }

    WorkflowService(WorkflowRepository workflowRepository, GitHubClient gitHubClient, AuthService authService,
                    Pacing pacing, Executor executor, Sleeper sleeper, Clock clock) {
        this.workflowRepository = workflowRepository;
        this.gitHubClient = gitHubClient;
        this.authService = authService;
        this.pacing = pacing;
        this.executor = executor;
        this.sleeper = sleeper;
        this.clock = clock;

        this.internalWorkflowActiveDomainMap = new ConcurrentHashMap<>();
        log.info("Pipelines checked every {} ({} below {} API calls left)", pacing.interval(), pacing.slowInterval(), pacing.lowRateLimit());
    }

    /**
     * Validates and persists a new internal workflow for a user.
     *
     * @param userId              the user id
     * @param internalWorkflowDTO the workflow to save
     * @throws IllegalArgumentException if the workflow name is missing or already used by the user, it has no
     *                                  stages, or a stage's wait is out of bounds
     */
    public void saveWorkflow(String userId, InternalWorkflowDTO internalWorkflowDTO) {
        if (internalWorkflowDTO.getName() == null || internalWorkflowDTO.getName().trim().isEmpty())
            throw new IllegalArgumentException("Workflow name must not be empty");
        checkStages(internalWorkflowDTO.getStages());

        InternalWorkflowEntity internalWorkflowEntity = convertDtoToEntity(internalWorkflowDTO);
        internalWorkflowEntity.setId(UUID.randomUUID().toString());
        internalWorkflowEntity.setUserId(userId);

        authService.ensureUser(userId);
        try {
            workflowRepository.create(internalWorkflowEntity);
        } catch (PersistenceException e) {
            if (e.getReason() == PersistenceException.Reason.DUPLICATE)
                throw new IllegalArgumentException("A workflow named '" + internalWorkflowDTO.getName() + "' already exists");
            throw e;
        }
    }

    /**
     * Retrieves a user's persisted internal workflows.
     *
     * @param userId the user id
     * @return the list of internal workflows
     */
    public List<InternalWorkflowDTO> getWorkflows(String userId) {
        List<InternalWorkflowEntity> internalWorkflowEntities = workflowRepository.findByUser(userId);
        return internalWorkflowEntities.stream().map(this::convertEntityToDto).toList();
    }

    /**
     * Replaces the name and stages of one of the user's stored workflows: the
     * one named {@code originalName} when the update renames it, otherwise the
     * one named like the given workflow. If none matches, nothing is
     * persisted. A listed run of the workflow keeps its old name.
     *
     * @param userId          the user id
     * @param updatedWorkflow the workflow to persist in place of the existing one
     * @throws IllegalArgumentException if the workflow is {@code null}, its name is missing or already used by
     *                                  another of the user's workflows, it has no stages, or a stage's wait is
     *                                  out of bounds
     */
    public void updateWorkflow(String userId, InternalWorkflowDTO updatedWorkflow) {
        if (updatedWorkflow == null || updatedWorkflow.getName() == null || updatedWorkflow.getName().trim().isEmpty())
            throw new IllegalArgumentException("Workflow name must not be empty");
        checkStages(updatedWorkflow.getStages());

        String name = updatedWorkflow.getName();
        String originalName = updatedWorkflow.getOriginalName();
        String currentName = originalName == null || originalName.trim().isEmpty() ? name : originalName;
        Optional<InternalWorkflowEntity> stored = findByName(userId, currentName);
        if (stored.isEmpty()) {
            log.debug("User {} has no workflow '{}' to update", userId, LogSafe.of(currentName));
            return;
        }
        if (!name.equals(currentName) && findByName(userId, name).isPresent())
            throw new IllegalArgumentException("A workflow named '" + name + "' already exists");

        stored.get().setName(name);
        stored.get().setStages(convertDtoToEntity(updatedWorkflow).getStages());
        try {
            workflowRepository.update(stored.get());
        } catch (PersistenceException e) {
            if (e.getReason() == PersistenceException.Reason.DUPLICATE)
                throw new IllegalArgumentException("A workflow named '" + name + "' already exists");
            throw e;
        }
        if (name.equals(currentName))
            log.debug("Updated workflow '{}' of user {}", LogSafe.of(name), userId);
        else
            log.debug("Updated workflow '{}' of user {}, renamed to '{}'", LogSafe.of(currentName), userId, LogSafe.of(name));
    }

    /**
     * Deletes the user's stored workflow with the given name. If none matches,
     * nothing is changed.
     *
     * @param userId       the user id
     * @param workflowName the name of the workflow to delete
     * @throws IllegalArgumentException if the name is {@code null} or empty
     */
    public void deleteWorkflow(String userId, String workflowName) {
        if (workflowName == null || workflowName.trim().isEmpty())
            throw new IllegalArgumentException("Workflow name must not be empty");

        Optional<InternalWorkflowEntity> stored = findByName(userId, workflowName);
        if (stored.isEmpty()) {
            log.debug("User {} has no workflow '{}' to delete", userId, LogSafe.of(workflowName));
            return;
        }

        workflowRepository.deleteById(stored.get().getId());
        log.debug("Deleted workflow '{}' of user {}", LogSafe.of(workflowName), userId);
    }

    /**
     * Retrieves the last run of each of a user's workflows, active or ended.
     *
     * @param userId the user id
     * @return the runs, in start order
     */
    public List<InternalWorkflowActiveDTO> getInternalWorkflowActiveList(String userId) {
        Map<String, Worker> active = activeWorkflowsOf(userId);
        synchronized (active) {
            return active.values().stream()
                    .map(worker -> convertDomainToDto(worker.domain))
                    .toList();
        }
    }

    /**
     * Tells, for each of the user's ended runs that didn't fully succeed,
     * which stages to run again: the ones that failed, were stopped, or never
     * started because the run ended first. Stages left out of the run are not
     * listed.
     *
     * @param userId the user id
     * @return the stage indexes (from 0) by workflow name; a run with none to retry is absent
     */
    public Map<String, List<Integer>> getStagesToRetry(String userId) {
        Map<String, List<Integer>> retry = new LinkedHashMap<>();
        Map<String, Worker> active = activeWorkflowsOf(userId);
        synchronized (active) {
            for (Worker worker : active.values()) {
                if (worker.domain.isActive())
                    continue;
                List<Integer> indexes = worker.domain.getStages().stream()
                        .filter(stage -> stage.getStatus() == StageStatus.FAILED || stage.getStatus() == StageStatus.STOPPED
                                || stage.getStatus() == StageStatus.CANCELLED)
                        .map(InternalWorkflowStageActiveDomain::getIndex)
                        .toList();
                if (!indexes.isEmpty())
                    retry.put(worker.domain.getWorkflowName(), indexes);
            }
        }
        return retry;
    }

    /**
     * Starts a workflow from the submitted definition, including the per-stage
     * runtime values entered in the start dialog. The workflow must exist among
     * the user's stored workflows; the submitted stages (with any start-time
     * overrides) drive this run without changing what is persisted. A stage
     * marked {@code skip} is shown as skipped and doesn't run; it still marks
     * where its group starts. The run goes on in the background and replaces
     * the previous run of the same workflow on the dashboard.
     *
     * @param userId   the user id
     * @param workflow the workflow name and its stages, as submitted by the start dialog
     * @throws InvalidWorkflowException if the workflow is empty, every stage is skipped, a stage's wait is out
     *                                  of bounds, the user has no workflow with the given name, or that workflow
     *                                  is still running
     */
    public void startWorkflow(String userId, InternalWorkflowDTO workflow) throws InvalidWorkflowException {
        if (workflow == null || workflow.getName() == null || workflow.getName().trim().isEmpty())
            throw new InvalidWorkflowException("Workflow name must not be empty");
        try {
            checkStages(workflow.getStages());
        } catch (IllegalArgumentException e) {
            throw new InvalidWorkflowException(e.getMessage());
        }
        List<InternalWorkflowStageDTO> stages = workflow.getStages();
        long running = stages.stream().filter(stage -> !skipped(stage)).count();
        if (running == 0)
            throw new InvalidWorkflowException("Pick at least one stage to run");

        String workflowName = workflow.getName();
        if (findByName(userId, workflowName).isEmpty())
            throw new InvalidWorkflowException("Internal workflow not found: " + workflowName);

        InternalWorkflowActiveDomain run = convertEntityToDomain(convertDtoToEntity(workflow));
        for (int i = 0; i < stages.size(); i++) {
            if (skipped(stages.get(i)))
                run.getStages().get(i).setStatus(StageStatus.SKIPPED);
        }
        Worker worker = new Worker(userId, run);
        Map<String, Worker> active = activeWorkflowsOf(userId);
        synchronized (active) {
            Worker previous = active.get(workflowName);
            if (previous != null && previous.domain.isActive())
                throw new InvalidWorkflowException("Workflow '" + workflowName + "' is already running");
            active.remove(workflowName);
            active.put(workflowName, worker);
        }
        log.info("User {} started workflow '{}' ({} of {} stage(s))", userId, LogSafe.of(workflowName), running, stages.size());
        executor.execute(worker::run);
    }

    /**
     * Stops the user's workflow with the given name, if it is running. The run
     * stays listed as stopped; pipelines already dispatched go on on GitHub.
     *
     * @param userId       the user id
     * @param workflowName the name of the workflow to stop
     */
    public void stopWorkflow(String userId, String workflowName) {
        Worker worker = activeWorkflowsOf(userId).get(workflowName);
        if (worker != null && worker.domain.isActive()) {
            log.info("User {} stopped workflow '{}'", userId, LogSafe.of(workflowName));
            worker.stop();
        }
    }

    /**
     * Removes the user's ended run of a workflow from the list. A run that is
     * still active stays (stop it first).
     *
     * @param userId       the user id
     * @param workflowName the workflow name
     * @return {@code true} if a run was removed
     */
    public boolean dismissWorkflow(String userId, String workflowName) {
        Map<String, Worker> active = activeWorkflowsOf(userId);
        synchronized (active) {
            Worker worker = active.get(workflowName);
            if (worker == null || worker.domain.isActive())
                return false;
            active.remove(workflowName);
            return true;
        }
    }

    /**
     * Checks that a workflow has stages and that each stage's wait, if it
     * waits, is within {@value #MIN_WAIT_SECONDS} and {@value #MAX_WAIT_SECONDS}
     * seconds.
     *
     * @param stages the workflow's stages
     * @throws IllegalArgumentException if there are no stages or a wait is out of bounds
     */
    private void checkStages(List<InternalWorkflowStageDTO> stages) {
        if (stages == null || stages.isEmpty())
            throw new IllegalArgumentException("Workflow must have at least one stage");

        for (InternalWorkflowStageDTO stage : stages) {
            boolean waits = stage.getWaitMode() != null && stage.getWaitMode() != InternalWorkflowStageDTO.WaitMode.NONE;
            Integer seconds = stage.getWaitSeconds();
            if (waits && seconds != null && (seconds < MIN_WAIT_SECONDS || seconds > MAX_WAIT_SECONDS))
                throw new IllegalArgumentException("A wait must be between " + MIN_WAIT_SECONDS + " and " + MAX_WAIT_SECONDS + " seconds");
        }
    }

    /**
     * Finds one of a user's stored workflows by name.
     *
     * @param userId       the user id
     * @param workflowName the workflow name
     * @return the workflow, or empty if the user has none with that name
     */
    private Optional<InternalWorkflowEntity> findByName(String userId, String workflowName) {
        return workflowRepository.findByUser(userId).stream()
                .filter(workflow -> workflow.getName().equals(workflowName))
                .findFirst();
    }

    /**
     * The workflow runs of a user, created empty on first use.
     *
     * @param userId the user id
     * @return the user's runs, keyed by workflow name, in start order
     */
    private Map<String, Worker> activeWorkflowsOf(String userId) {
        return internalWorkflowActiveDomainMap.computeIfAbsent(userId, id -> Collections.synchronizedMap(new LinkedHashMap<>()));
    }

    /**
     * Executes a commit stage: reads the target file, applies the stage's commit
     * operation to its content and commits the result back through the GitHub
     * contents API. Setting the content of a missing file creates it (a commit
     * without a SHA). A merge goes through the merges API instead.
     *
     * @param stage the commit stage to execute
     * @param token the GitHub token to authenticate with
     * @throws IllegalStateException if the stage is incomplete, the file cannot
     *                               be read, or the commit is rejected
     */
    private void executeCommitStage(InternalWorkflowStageActiveDomain stage, String token) {
        RepositoryDomain repository = stage.getRepository();
        if (repository == null)
            throw new IllegalStateException("Commit stage has no repository");
        if (stage.getCommitOperation() == null)
            throw new IllegalStateException("Commit stage has no commit operation");
        if (stage.getCommitOperation() == InternalWorkflowStageActiveDomain.CommitOperation.MERGE) {
            executeMergeStage(stage, token);
            return;
        }

        String owner = repository.getOwner();
        String name = repository.getName();
        String branch = stage.getTargetBranch();

        String filePath = stage.getCommitFilePath();
        if (filePath == null || filePath.trim().isEmpty()) {
            if (stage.getCommitOperation() == InternalWorkflowStageActiveDomain.CommitOperation.BUMP_MAVEN_VERSION)
                filePath = DEFAULT_POM_PATH;
            else
                throw new IllegalStateException("Commit stage has no file path");
        }

        FileContentAPI file = gitHubClient.getFileContent(owner, name, filePath, branch, token);

        String newContent;
        switch (stage.getCommitOperation()) {
            case BUMP_MAVEN_VERSION -> {
                if (file == null)
                    throw new IllegalStateException("File not found: " + filePath + " in " + owner + "/" + name);
                newContent = bumpMavenVersion(file.content(), stage.getVersionPart());
            }
            case FIND_AND_REPLACE_REGEX -> {
                if (file == null)
                    throw new IllegalStateException("File not found: " + filePath + " in " + owner + "/" + name);
                newContent = file.content().replaceAll(stage.getCommitFindRegex(), stage.getCommitContent());
            }
            default -> newContent = stage.getCommitContent();
        }

        String message = stage.getCommitMessage();
        if (message == null || message.trim().isEmpty())
            message = "Update " + filePath;

        boolean committed = gitHubClient.updateFileContent(owner, name, filePath, branch, newContent, message, file == null ? null : file.sha(), token);
        if (!committed)
            throw new IllegalStateException("Failed to commit " + filePath + " to " + owner + "/" + name);
    }

    /**
     * Executes a merge stage: merges the stage's branch into its base branch
     * ({@value #DEFAULT_BRANCH} when it has none) with a merge commit. Nothing
     * to merge is a success, noted on the stage.
     *
     * @param stage the merge stage, with its repository
     * @param token the GitHub token to authenticate with
     * @throws IllegalStateException if the stage has no branch to merge, or
     *                               GitHub refuses the merge (a conflict, a
     *                               protected branch, a missing branch)
     */
    private void executeMergeStage(InternalWorkflowStageActiveDomain stage, String token) {
        String owner = stage.getRepository().getOwner();
        String name = stage.getRepository().getName();
        String head = stage.getTargetBranch();
        if (head == null || head.trim().isEmpty())
            throw new IllegalStateException("Merge stage has no branch to merge");
        String base = mergeBaseOf(stage);

        String message = stage.getCommitMessage();
        if (message == null || message.trim().isEmpty())
            message = "Merge " + head + " into " + base;

        MergeAPI merge = gitHubClient.merge(owner, name, base, head, message, token);
        switch (merge.status()) {
            case 201 -> log.debug("Merged {} into {} on {}/{}", head, base, owner, name);
            case 204 -> stage.setNote("Nothing to merge: " + base + " already has " + head);
            case 409 -> throw new IllegalStateException("Merge conflict: " + head + " into " + base + " on " + owner + "/" + name);
            default -> throw new IllegalStateException("Failed to merge " + head + " into " + base + " on " + owner + "/" + name
                    + ": " + merge.message());
        }
    }

    /**
     * Executes a branch stage: creates the stage's branch at the latest commit
     * of its source branch ({@value #DEFAULT_BRANCH} when it has none). A
     * branch that already exists is a success, left as it is and noted on the
     * stage, so a workflow can run again.
     *
     * @param stage the branch stage
     * @param token the GitHub token to authenticate with
     * @throws IllegalStateException if the stage has no repository or no branch
     *                               to create, or GitHub refuses it (a source
     *                               branch that doesn't exist, an invalid name)
     */
    private void executeBranchStage(InternalWorkflowStageActiveDomain stage, String token) {
        RepositoryDomain repository = stage.getRepository();
        if (repository == null)
            throw new IllegalStateException("Branch stage has no repository");
        String branch = stage.getTargetBranch();
        if (branch == null || branch.trim().isEmpty())
            throw new IllegalStateException("Branch stage has no branch to create");
        branch = branch.trim();
        String from = sourceBranchOf(stage);
        String owner = repository.getOwner();
        String name = repository.getName();

        CreateBranchAPI created = gitHubClient.createBranch(owner, name, branch, from, token);
        if (created.status() == 201)
            log.debug("Created branch {} from {} on {}/{}", branch, from, owner, name);
        else if (created.status() == 422 && created.message() != null && created.message().contains("already exists"))
            stage.setNote("Branch " + branch + " already exists, left as it is");
        else
            throw new IllegalStateException("Failed to create branch " + branch + " from " + from + " on " + owner + "/" + name
                    + ": " + created.message());
    }

    /**
     * Executes a pipeline stage by dispatching a {@code workflow_dispatch} event
     * for the stage's workflow file on its target branch.
     *
     * @param stage the pipeline stage to execute
     * @param token the GitHub token to authenticate with
     * @throws IllegalStateException if the stage is incomplete or the dispatch is rejected
     */
    private void executeWorkflowStage(InternalWorkflowStageActiveDomain stage, String token) {
        RepositoryDomain repository = stage.getRepository();
        if (repository == null)
            throw new IllegalStateException("Pipeline stage has no repository");

        String workflowFileName = extractWorkflowFileName(stage.getWorkflowUrl());
        if (!gitHubClient.dispatchWorkflow(repository.getOwner(), repository.getName(), workflowFileName, refOf(stage), token))
            throw new IllegalStateException("Failed to dispatch pipeline " + workflowFileName + " on " + repository.getOwner() + "/" + repository.getName());
    }

    /**
     * Asks GitHub how a dispatched pipeline is doing: first which run the
     * dispatch created, then that run's state. One API call.
     *
     * @param stage the pipeline stage, running
     * @param token the GitHub token to authenticate with
     * @return {@code true} once its run succeeded; {@code false} while it is
     *         queued or running, not listed yet, or GitHub didn't answer
     * @throws IllegalStateException if the run ended without success, or no run
     *                               showed up within the lookup timeout
     */
    private boolean checkPipeline(InternalWorkflowStageActiveDomain stage, String token) {
        String owner = stage.getRepository().getOwner();
        String name = stage.getRepository().getName();
        String workflowFileName = extractWorkflowFileName(stage.getWorkflowUrl());

        WorkflowRunAPI run;
        if (stage.getRunId() == null) {
            run = gitHubClient.findDispatchedRun(owner, name, workflowFileName, refOf(stage), stage.getStartedAt().minus(CLOCK_SKEW), token);
            if (run == null) {
                if (Duration.between(stage.getStartedAt(), clock.instant()).compareTo(pacing.runLookupTimeout()) > 0)
                    throw new IllegalStateException("No run of " + workflowFileName + " showed up on " + owner + "/" + name);
                return false;
            }
            stage.setRunId(run.getId());
            stage.setRunUrl(run.getUrl());
            log.debug("Pipeline {} on {}/{} is run {}", workflowFileName, owner, name, run.getId());
        } else {
            run = gitHubClient.getRun(owner, name, stage.getRunId(), token);
            if (run == null)
                return false;
        }

        if (!"completed".equals(run.getStatus()))
            return false;
        if (!"success".equals(run.getConclusion()))
            throw new IllegalStateException("Pipeline " + workflowFileName + " on " + owner + "/" + name + " ended with " + run.getConclusion());
        return true;
    }

    /**
     * How long to wait before the next check on GitHub: the usual interval,
     * or the slow one when the user's API calls run low. Reading the rate
     * limit costs no call.
     *
     * @param token the GitHub token the checks use
     * @return the wait
     */
    private Duration nextCheckIn(String token) {
        return lowOnCalls(token) ? pacing.slowInterval() : pacing.interval();
    }

    /**
     * How long to wait before the next check of a stage waiting for its
     * branch to be idle: the stage's own wait, or the slow interval when the
     * user's API calls run low and it is longer.
     *
     * @param wait  the stage's wait between checks
     * @param token the GitHub token the checks use
     * @return the wait
     */
    private Duration nextIdleCheckIn(Duration wait, String token) {
        return pacing.slowInterval().compareTo(wait) > 0 && lowOnCalls(token) ? pacing.slowInterval() : wait;
    }

    /**
     * Tells whether the user's API calls run low. Reading the rate limit costs
     * no call.
     *
     * @param token the GitHub token the checks use
     * @return {@code true} when fewer than {@code low-rate-limit} calls are left
     */
    private boolean lowOnCalls(String token) {
        RateLimitAPI rateLimit = gitHubClient.getRateLimit(token);
        if (rateLimit != null && rateLimit.remaining() < pacing.lowRateLimit()) {
            log.debug("{} GitHub API calls left, checking GitHub every {}", rateLimit.remaining(), pacing.slowInterval());
            return true;
        }
        return false;
    }

    /**
     * Converts a workflow run to its DTO representation.
     *
     * @param workflowActiveDomain the run to convert
     * @return the corresponding DTO
     */
    private InternalWorkflowActiveDTO convertDomainToDto(InternalWorkflowActiveDomain workflowActiveDomain) {
        InternalWorkflowActiveDTO internalWorkflowActiveDTO = new InternalWorkflowActiveDTO();
        internalWorkflowActiveDTO.setWorkflowName(workflowActiveDomain.getWorkflowName());
        internalWorkflowActiveDTO.setStatus(workflowActiveDomain.getStatus().name().toLowerCase(Locale.ROOT));
        internalWorkflowActiveDTO.setActive(workflowActiveDomain.isActive());
        internalWorkflowActiveDTO.setStageCount(workflowActiveDomain.getStages().size());
        internalWorkflowActiveDTO.setStages(convertStageDomainToDto(workflowActiveDomain.getStages()));
        internalWorkflowActiveDTO.setCurrentStages(convertStageDomainToDto(workflowActiveDomain.getCurrentStages()));
        internalWorkflowActiveDTO.setNextStages(convertStageDomainToDto(workflowActiveDomain.getNextStages()));
        internalWorkflowActiveDTO.setStartedAt(workflowActiveDomain.getStartedAt());
        internalWorkflowActiveDTO.setStartedAtText(format(workflowActiveDomain.getStartedAt()));
        internalWorkflowActiveDTO.setFinishedAtText(format(workflowActiveDomain.getFinishedAt()));
        internalWorkflowActiveDTO.setError(workflowActiveDomain.getError());
        internalWorkflowActiveDTO.setExpectedCompletionTimeSeconds(workflowActiveDomain.getExpectedCompletionTimeSeconds());
        return internalWorkflowActiveDTO;
    }

    /**
     * Converts a persisted {@link InternalWorkflowEntity} to a runtime domain object.
     *
     * @param internalWorkflowEntity the entity to convert
     * @return the corresponding domain object
     */
    private InternalWorkflowActiveDomain convertEntityToDomain(InternalWorkflowEntity internalWorkflowEntity) {
        List<InternalWorkflowStageActiveDomain> internalWorkflowStageActiveDomains = new LinkedList<>();

        int index = 0;
        for (InternalWorkflowStageEntity stageEntity : internalWorkflowEntity.getStages()) {
            InternalWorkflowStageActiveDomain internalWorkflowStageActiveDomain = new InternalWorkflowStageActiveDomain();
            internalWorkflowStageActiveDomain.setIndex(index++);
            InternalWorkflowStageEntity.RepositoryRef repository = stageEntity.getRepository();
            if (repository != null)
                internalWorkflowStageActiveDomain.setRepository(new RepositoryDomain(repository.getOwner(), repository.getName()));
            internalWorkflowStageActiveDomain.setTask(stageEntity.getTask() != null ? InternalWorkflowStageActiveDomain.StageTask.valueOf(stageEntity.getTask()) : null);
            internalWorkflowStageActiveDomain.setCommitOperation(stageEntity.getCommitOperation() != null ? InternalWorkflowStageActiveDomain.CommitOperation.valueOf(stageEntity.getCommitOperation()) : null);
            internalWorkflowStageActiveDomain.setTargetBranch(stageEntity.getTargetBranch());
            internalWorkflowStageActiveDomain.setCommitFilePath(stageEntity.getCommitFilePath());
            internalWorkflowStageActiveDomain.setCommitFindRegex(stageEntity.getCommitFindRegex());
            internalWorkflowStageActiveDomain.setCommitContent(stageEntity.getCommitContent());
            internalWorkflowStageActiveDomain.setCommitMessage(stageEntity.getCommitMessage());
            internalWorkflowStageActiveDomain.setVersionPart(stageEntity.getVersionPart() != null ? InternalWorkflowStageActiveDomain.VersionPart.valueOf(stageEntity.getVersionPart()) : null);
            internalWorkflowStageActiveDomain.setWorkflowUrl(stageEntity.getWorkflowUrl());
            internalWorkflowStageActiveDomain.setRunMode(stageEntity.getRunMode() != null ? InternalWorkflowStageActiveDomain.RunMode.valueOf(stageEntity.getRunMode()) : null);
            internalWorkflowStageActiveDomain.setMergeBase(stageEntity.getMergeBase());
            internalWorkflowStageActiveDomain.setSourceBranch(stageEntity.getSourceBranch());
            internalWorkflowStageActiveDomain.setWaitMode(stageEntity.getWaitMode() != null ? InternalWorkflowStageActiveDomain.WaitMode.valueOf(stageEntity.getWaitMode()) : null);
            internalWorkflowStageActiveDomain.setWaitSeconds(stageEntity.getWaitSeconds());
            internalWorkflowStageActiveDomains.add(internalWorkflowStageActiveDomain);
        }

        return new InternalWorkflowActiveDomain(internalWorkflowEntity.getName(), internalWorkflowStageActiveDomains);
    }

    /**
     * Converts a workflow DTO to a persistable entity.
     *
     * @param internalWorkflowDTO the DTO to convert
     * @return the corresponding entity
     */
    private InternalWorkflowEntity convertDtoToEntity(InternalWorkflowDTO internalWorkflowDTO) {
        List<InternalWorkflowStageEntity> stagesEntity = new LinkedList<>();

        for (InternalWorkflowStageDTO stageDTO : internalWorkflowDTO.getStages()) {
            InternalWorkflowStageEntity internalWorkflowStageEntity = new InternalWorkflowStageEntity();
            RepositoryDTO repositoryDTO = stageDTO.getRepository();
            if (repositoryDTO != null)
                internalWorkflowStageEntity.setRepository(new InternalWorkflowStageEntity.RepositoryRef(repositoryDTO.getOwner(), repositoryDTO.getName()));
            internalWorkflowStageEntity.setTask(stageDTO.getTask() != null ? stageDTO.getTask().name() : null);
            internalWorkflowStageEntity.setCommitOperation(stageDTO.getCommitOperation() != null ? stageDTO.getCommitOperation().name() : null);
            internalWorkflowStageEntity.setTargetBranch(stageDTO.getTargetBranch());
            internalWorkflowStageEntity.setCommitFilePath(stageDTO.getCommitFilePath());
            internalWorkflowStageEntity.setCommitFindRegex(stageDTO.getCommitFindRegex());
            internalWorkflowStageEntity.setCommitContent(stageDTO.getCommitContent());
            internalWorkflowStageEntity.setCommitMessage(stageDTO.getCommitMessage());
            internalWorkflowStageEntity.setVersionPart(stageDTO.getVersionPart() != null ? stageDTO.getVersionPart().name() : null);
            internalWorkflowStageEntity.setWorkflowUrl(stageDTO.getWorkflowUrl());
            internalWorkflowStageEntity.setRunMode(stageDTO.getRunMode() != null ? stageDTO.getRunMode().name() : null);
            internalWorkflowStageEntity.setMergeBase(stageDTO.getMergeBase());
            internalWorkflowStageEntity.setSourceBranch(stageDTO.getSourceBranch());
            internalWorkflowStageEntity.setWaitMode(stageDTO.getWaitMode() != null ? stageDTO.getWaitMode().name() : null);
            internalWorkflowStageEntity.setWaitSeconds(stageDTO.getWaitSeconds());
            stagesEntity.add(internalWorkflowStageEntity);
        }

        return new InternalWorkflowEntity(internalWorkflowDTO.getName(), stagesEntity);
    }

    /**
     * Converts a persisted workflow entity to its DTO representation.
     *
     * @param internalWorkflowEntity the entity to convert
     * @return the corresponding DTO
     */
    private InternalWorkflowDTO convertEntityToDto(InternalWorkflowEntity internalWorkflowEntity) {
        List<InternalWorkflowStageDTO> stages = new LinkedList<>();

        for (InternalWorkflowStageEntity stageEntity : internalWorkflowEntity.getStages()) {
            InternalWorkflowStageDTO stageDTO = new InternalWorkflowStageDTO();
            InternalWorkflowStageEntity.RepositoryRef repository = stageEntity.getRepository();
            if (repository != null)
                stageDTO.setRepository(new RepositoryDTO(repository.getOwner(), repository.getName()));
            stageDTO.setTask(stageEntity.getTask() != null ? InternalWorkflowStageDTO.StageTask.valueOf(stageEntity.getTask()) : null);
            stageDTO.setCommitOperation(stageEntity.getCommitOperation() != null ? InternalWorkflowStageDTO.CommitOperation.valueOf(stageEntity.getCommitOperation()) : null);
            stageDTO.setTargetBranch(stageEntity.getTargetBranch());
            stageDTO.setCommitFilePath(stageEntity.getCommitFilePath());
            stageDTO.setCommitFindRegex(stageEntity.getCommitFindRegex());
            stageDTO.setCommitContent(stageEntity.getCommitContent());
            stageDTO.setCommitMessage(stageEntity.getCommitMessage());
            stageDTO.setVersionPart(stageEntity.getVersionPart() != null ? InternalWorkflowStageDTO.VersionPart.valueOf(stageEntity.getVersionPart()) : null);
            stageDTO.setWorkflowUrl(stageEntity.getWorkflowUrl());
            stageDTO.setRunMode(stageEntity.getRunMode() != null ? InternalWorkflowStageDTO.RunMode.valueOf(stageEntity.getRunMode()) : null);
            stageDTO.setMergeBase(stageEntity.getMergeBase());
            stageDTO.setSourceBranch(stageEntity.getSourceBranch());
            stageDTO.setWaitMode(stageEntity.getWaitMode() != null ? InternalWorkflowStageDTO.WaitMode.valueOf(stageEntity.getWaitMode()) : null);
            stageDTO.setWaitSeconds(stageEntity.getWaitSeconds());
            stages.add(stageDTO);
        }

        return new InternalWorkflowDTO(internalWorkflowEntity.getName(), stages);
    }

    /**
     * Converts a list of active-stage domain objects to their DTO representations.
     *
     * @param internalWorkflowStageActiveDomains the domain objects to convert
     * @return the corresponding DTOs
     */
    private List<InternalWorkflowStageActiveDTO> convertStageDomainToDto(List<InternalWorkflowStageActiveDomain> internalWorkflowStageActiveDomains) {
        List<InternalWorkflowStageActiveDTO> internalWorkflowStageActiveDTOS = new LinkedList<>();

        for (InternalWorkflowStageActiveDomain internalWorkflowStageActiveDomain : internalWorkflowStageActiveDomains) {
            InternalWorkflowStageActiveDTO internalWorkflowStageActiveDTO = new InternalWorkflowStageActiveDTO();
            internalWorkflowStageActiveDTO.setIndex(internalWorkflowStageActiveDomain.getIndex());
            internalWorkflowStageActiveDTO.setTitle(buildStageTitle(internalWorkflowStageActiveDomain));
            internalWorkflowStageActiveDTO.setDetails(buildStageDetails(internalWorkflowStageActiveDomain));
            internalWorkflowStageActiveDTO.setStatus(internalWorkflowStageActiveDomain.getStatus().name().toLowerCase(Locale.ROOT));
            internalWorkflowStageActiveDTO.setParallel(internalWorkflowStageActiveDomain.getIndex() > 0
                    && internalWorkflowStageActiveDomain.getRunMode() == InternalWorkflowStageActiveDomain.RunMode.WITH_PREVIOUS);
            internalWorkflowStageActiveDTO.setRunUrl(internalWorkflowStageActiveDomain.getRunUrl());
            internalWorkflowStageActiveDTO.setNote(internalWorkflowStageActiveDomain.getNote());
            internalWorkflowStageActiveDTO.setError(internalWorkflowStageActiveDomain.getError());
            internalWorkflowStageActiveDTO.setStartedAt(internalWorkflowStageActiveDomain.getStartedAt());
            internalWorkflowStageActiveDTO.setExpectedDurationSeconds(internalWorkflowStageActiveDomain.getExpectedDurationSeconds());
            internalWorkflowStageActiveDTOS.add(internalWorkflowStageActiveDTO);
        }

        return internalWorkflowStageActiveDTOS;
    }

    /**
     * Builds the human-readable title of an active stage, combining its repository
     * and task type.
     *
     * @param stage the active stage to describe
     * @return the stage title, e.g. {@code owner/name - Commit}
     */
    private String buildStageTitle(InternalWorkflowStageActiveDomain stage) {
        StringBuilder title = new StringBuilder();

        RepositoryDomain repository = stage.getRepository();
        if (repository != null)
            title.append(repository.getOwner()).append("/").append(repository.getName());

        if (stage.getTask() != null) {
            if (!title.isEmpty())
                title.append(" - ");
            title.append(switch (stage.getTask()) {
                case COMMIT -> "Commit";
                case WORKFLOW -> "Pipeline";
                case BRANCH -> "Branch";
            });
        }

        return title.toString();
    }

    /**
     * Builds the detail text describing an active stage's action, mirroring the
     * summary shown in the workflow UI.
     *
     * @param stage the active stage to describe
     * @return the stage detail text
     */
    private String buildStageDetails(InternalWorkflowStageActiveDomain stage) {
        StringBuilder details = new StringBuilder();

        if (stage.getTask() == InternalWorkflowStageActiveDomain.StageTask.COMMIT) {
            InternalWorkflowStageActiveDomain.CommitOperation commitOperation = stage.getCommitOperation();
            if (commitOperation == InternalWorkflowStageActiveDomain.CommitOperation.BUMP_MAVEN_VERSION)
                details.append("bump Maven version");
            else if (commitOperation == InternalWorkflowStageActiveDomain.CommitOperation.FIND_AND_REPLACE_REGEX)
                details.append("replace /").append(stage.getCommitFindRegex()).append("/ in ").append(stage.getCommitFilePath());
            else if (commitOperation == InternalWorkflowStageActiveDomain.CommitOperation.SET_FILE_CONTENT)
                details.append("set content of ").append(stage.getCommitFilePath());
            else if (commitOperation == InternalWorkflowStageActiveDomain.CommitOperation.MERGE)
                details.append("merge ").append(stage.getTargetBranch() == null ? "(no branch)" : stage.getTargetBranch())
                        .append(" into ").append(mergeBaseOf(stage));
        } else if (stage.getTask() == InternalWorkflowStageActiveDomain.StageTask.WORKFLOW) {
            details.append("pipeline: ").append(stage.getWorkflowUrl());
        } else if (stage.getTask() == InternalWorkflowStageActiveDomain.StageTask.BRANCH) {
            details.append("create branch ").append(stage.getTargetBranch() == null ? "(no branch)" : stage.getTargetBranch())
                    .append(" from ").append(sourceBranchOf(stage));
        }

        boolean merge = stage.getTask() == InternalWorkflowStageActiveDomain.StageTask.COMMIT
                && stage.getCommitOperation() == InternalWorkflowStageActiveDomain.CommitOperation.MERGE;
        boolean branch = stage.getTask() == InternalWorkflowStageActiveDomain.StageTask.BRANCH;
        if (!merge && !branch && stage.getTargetBranch() != null && !stage.getTargetBranch().isEmpty()) {
            if (!details.isEmpty())
                details.append(" ");
            details.append("on ").append(stage.getTargetBranch());
        }

        if (stage.getWaitMode() == InternalWorkflowStageActiveDomain.WaitMode.DELAY)
            details.append(" · waits ").append(waitOf(stage).toSeconds()).append(" s first");
        else if (stage.getWaitMode() == InternalWorkflowStageActiveDomain.WaitMode.UNTIL_IDLE)
            details.append(" · waits until no runs on the branch (checks every ").append(waitOf(stage).toSeconds()).append(" s)");

        return details.toString();
    }

    /**
     * The ref a pipeline stage is dispatched on.
     *
     * @param stage the pipeline stage
     * @return its target branch, or {@value #DEFAULT_BRANCH} when it has none
     */
    private static String refOf(InternalWorkflowStageActiveDomain stage) {
        return stage.getTargetBranch() == null || stage.getTargetBranch().trim().isEmpty()
                ? DEFAULT_BRANCH
                : stage.getTargetBranch();
    }

    /**
     * The branch a merge stage merges into.
     *
     * @param stage the merge stage
     * @return its base branch, or {@value #DEFAULT_BRANCH} when it has none
     */
    private static String mergeBaseOf(InternalWorkflowStageActiveDomain stage) {
        return stage.getMergeBase() == null || stage.getMergeBase().trim().isEmpty()
                ? DEFAULT_BRANCH
                : stage.getMergeBase().trim();
    }

    /**
     * The branch a branch stage's new branch starts from.
     *
     * @param stage the branch stage
     * @return its source branch, or {@value #DEFAULT_BRANCH} when it has none
     */
    private static String sourceBranchOf(InternalWorkflowStageActiveDomain stage) {
        return stage.getSourceBranch() == null || stage.getSourceBranch().trim().isEmpty()
                ? DEFAULT_BRANCH
                : stage.getSourceBranch().trim();
    }

    /**
     * The branch whose runs a stage waiting until idle watches: for a branch
     * stage the branch it starts from (the new one doesn't exist yet), for any
     * other stage the branch it acts on.
     *
     * @param stage the waiting stage
     * @return the branch to watch
     */
    private static String waitBranchOf(InternalWorkflowStageActiveDomain stage) {
        return stage.getTask() == InternalWorkflowStageActiveDomain.StageTask.BRANCH ? sourceBranchOf(stage) : refOf(stage);
    }

    /**
     * How long a stage waits, or between its checks on GitHub.
     *
     * @param stage the stage
     * @return its wait, or {@value #DEFAULT_WAIT_SECONDS} seconds when it has none
     */
    private static Duration waitOf(InternalWorkflowStageActiveDomain stage) {
        return Duration.ofSeconds(stage.getWaitSeconds() == null ? DEFAULT_WAIT_SECONDS : stage.getWaitSeconds());
    }

    /**
     * Extracts the workflow file name (e.g. {@code ci.yml}) from a stage's
     * workflow URL or path, which is the identifier the dispatch endpoint expects.
     *
     * @param workflowUrl the workflow URL or path stored on the stage
     * @return the workflow file name
     * @throws IllegalStateException if the URL is missing or has no file segment
     */
    private static String extractWorkflowFileName(String workflowUrl) {
        if (workflowUrl == null || workflowUrl.trim().isEmpty())
            throw new IllegalStateException("Pipeline stage has no workflow URL");

        String fileName = workflowUrl.substring(workflowUrl.lastIndexOf('/') + 1);
        if (fileName.isEmpty())
            throw new IllegalStateException("Cannot extract workflow file name from: " + workflowUrl);
        return fileName;
    }

    /**
     * Bumps the project version in a {@code pom.xml} by the requested component,
     * resetting the lower components (a minor bump zeroes the patch, a major bump
     * zeroes both) and preserving any qualifier suffix (e.g. {@code -SNAPSHOT}).
     * Versions inside the {@code <parent>} block are skipped so the parent
     * reference is left untouched.
     *
     * @param pomContent  the current content of the pom.xml
     * @param versionPart which component to increment; {@code null} means patch
     * @return the content with the version bumped
     * @throws IllegalStateException if no version tag can be found
     */
    private static String bumpMavenVersion(String pomContent, InternalWorkflowStageActiveDomain.VersionPart versionPart) {
        InternalWorkflowStageActiveDomain.VersionPart part =
                versionPart == null ? InternalWorkflowStageActiveDomain.VersionPart.PATCH : versionPart;

        int parentStart = pomContent.indexOf("<parent>");
        int parentEnd = pomContent.indexOf("</parent>");

        Matcher matcher = MAVEN_VERSION_PATTERN.matcher(pomContent);
        while (matcher.find()) {
            if (parentStart >= 0 && matcher.start() > parentStart && matcher.start() < parentEnd)
                continue;

            int major = Integer.parseInt(matcher.group(1));
            int minor = Integer.parseInt(matcher.group(2));
            int patch = Integer.parseInt(matcher.group(3));
            switch (part) {
                case MAJOR -> {
                    major++;
                    minor = 0;
                    patch = 0;
                }
                case MINOR -> {
                    minor++;
                    patch = 0;
                }
                case PATCH -> patch++;
            }

            String bumped = "<version>" + major + "." + minor + "." + patch + matcher.group(4) + "</version>";
            return new StringBuilder(pomContent).replace(matcher.start(), matcher.end(), bumped).toString();
        }
        throw new IllegalStateException("No Maven version found to bump");
    }

    /**
     * Tells whether the start dialog left a stage out of the run.
     *
     * @param stage the submitted stage
     * @return {@code true} if it is marked {@code skip}
     */
    private static boolean skipped(InternalWorkflowStageDTO stage) {
        return Boolean.TRUE.equals(stage.getSkip());
    }

    /**
     * The reason a group failed, from the errors of its failed stages.
     *
     * @param failures the errors, in the order the stages failed
     * @return the first error, saying how many more stages failed
     */
    private static String failureText(List<String> failures) {
        if (failures.size() == 1)
            return failures.getFirst();
        return failures.getFirst() + " (and " + (failures.size() - 1) + " more failed stage(s))";
    }

    /**
     * Formats a run instant for the dashboard.
     *
     * @param instant the instant, if any
     * @return the text, or {@code null} without an instant
     */
    private static String format(Instant instant) {
        return instant == null ? null : TIME_FORMATTER.format(instant);
    }

    /**
     * How often GitHub is asked about dispatched pipelines.
     *
     * @param firstCheck       wait after the dispatches before the first check
     *                         (GitHub needs a moment to list the run)
     * @param interval         wait between checks
     * @param slowInterval     wait between checks when API calls run low
     * @param lowRateLimit     fewer API calls left than this means "low"
     * @param runLookupTimeout how long a dispatched run may take to show up
     *                         before the stage fails
     * @param waitTimeout      how long a stage may wait for its branch to be
     *                         idle before it fails
     */
    record Pacing(Duration firstCheck, Duration interval, Duration slowInterval, int lowRateLimit, Duration runLookupTimeout,
                  Duration waitTimeout) {
    }

    /**
     * Waits for a while; {@link Thread#sleep(Duration)} outside tests.
     */
    @FunctionalInterface
    interface Sleeper {

        /**
         * Waits.
         *
         * @param duration how long
         * @throws InterruptedException if the workflow was stopped meanwhile
         */
        void sleep(Duration duration) throws InterruptedException;

    }

    /**
     * A stage of the running group that waits before it starts, and when it
     * is next due: the end of its delay, or its next check of the branch.
     * Only the workflow's thread uses it.
     */
    private static final class PendingStart {

        /**
         * The stage that waits.
         */
        private final InternalWorkflowStageActiveDomain stage;

        /**
         * Its delay, or the time between its checks of the branch.
         */
        private final Duration wait;

        /**
         * Whether it waits until no run is active on its branch (otherwise a
         * fixed delay).
         */
        private final boolean untilIdle;

        /**
         * When a wait until idle gives up.
         */
        private final Instant deadline;

        /**
         * When the wait is next due.
         */
        private Instant dueAt;

        /**
         * Checks in a row that found no active run.
         */
        private int idleChecks;

        private PendingStart(InternalWorkflowStageActiveDomain stage, Duration wait, boolean untilIdle, Instant deadline, Instant dueAt) {
            this.stage = stage;
            this.wait = wait;
            this.untilIdle = untilIdle;
            this.deadline = deadline;
            this.dueAt = dueAt;
        }

    }

    /**
     * Runs one workflow on a background thread: its stages group by group, a
     * group's pipelines followed on GitHub until they all end. The stages of a
     * group that wait before starting wait side by side. A failing stage
     * doesn't stop the rest of its group, but once the group is over the run
     * fails and the later groups don't run. Skipped stages never run. Stopping
     * interrupts the wait.
     */
    private final class Worker {

        /**
         * The user who started the workflow, whose GitHub token it runs with.
         */
        private final String userId;

        /**
         * The runtime state of the workflow being executed.
         */
        private final InternalWorkflowActiveDomain domain;

        /**
         * The thread running the workflow, while it runs.
         */
        private volatile Thread thread;

        /**
         * Whether the user asked to stop.
         */
        private volatile boolean stopRequested;

        private Worker(String userId, InternalWorkflowActiveDomain domain) {
            this.userId = userId;
            this.domain = domain;
        }

        /**
         * Runs the workflow to its end: succeeded, failed or stopped.
         */
        private void run() {
            thread = Thread.currentThread();
            domain.start(clock.instant());
            String name = LogSafe.of(domain.getWorkflowName());
            try {
                while (true) {
                    checkStopped();
                    List<InternalWorkflowStageActiveDomain> group = new ArrayList<>();
                    for (InternalWorkflowStageActiveDomain stage = domain.nextStage(); stage != null; stage = domain.nextStage())
                        group.add(stage);
                    if (group.isEmpty())
                        break;

                    group.removeIf(stage -> stage.getStatus() == StageStatus.SKIPPED);
                    if (!group.isEmpty())
                        runGroup(group);
                    domain.clearCurrentStages();
                }
                domain.finish(WorkflowStatus.SUCCEEDED, null, clock.instant());
                log.info("Workflow '{}' of user {} succeeded", name, userId);
            } catch (InterruptedException e) {
                endUnfinishedStages();
                domain.finish(WorkflowStatus.STOPPED, "Stopped by the user", clock.instant());
                log.info("Workflow '{}' of user {} stopped", name, userId);
            } catch (RuntimeException e) {
                endUnfinishedStages();
                domain.finish(WorkflowStatus.FAILED, e.getMessage(), clock.instant());
                log.warn("Workflow '{}' of user {} failed: {}", name, userId, LogSafe.of(e.getMessage()));
            } finally {
                thread = null;
            }
        }

        /**
         * Stops the workflow: interrupts its wait, or makes it stop before
         * its next step.
         */
        private void stop() {
            stopRequested = true;
            Thread running = thread;
            if (running != null)
                running.interrupt();
        }

        /**
         * Runs a group of stages: starts them all, then waits until its
         * pipelines' runs have ended. A stage without a wait starts right
         * away; the stages that wait do it side by side, each starting as soon
         * as its own wait is over, so one stage's wait never holds up another's.
         * Waits due at the same instant are handled in stage order. A stage
         * that fails is marked failed and the others carry on.
         *
         * @param group the stages, in order
         * @throws InterruptedException  if the workflow is stopped
         * @throws IllegalStateException once the group is over, if any of its
         *                               stages failed
         */
        private void runGroup(List<InternalWorkflowStageActiveDomain> group) throws InterruptedException {
            String token = authService.getGithubToken(userId);
            List<String> failures = new ArrayList<>();
            List<PendingStart> waiting = new ArrayList<>();
            try {
                for (InternalWorkflowStageActiveDomain stage : group) {
                    checkStopped();
                    try {
                        PendingStart pending = beginWait(stage, token);
                        if (pending == null)
                            startStage(stage, token);
                        else
                            waiting.add(pending);
                    } catch (RuntimeException e) {
                        failures.add(e.getMessage());
                    }
                }

                while (!waiting.isEmpty()) {
                    PendingStart next = waiting.getFirst();
                    for (PendingStart pending : waiting) {
                        if (pending.dueAt.isBefore(next.dueAt))
                            next = pending;
                    }
                    Duration left = Duration.between(clock.instant(), next.dueAt);
                    if (left.isPositive())
                        sleeper.sleep(left);
                    checkStopped();

                    try {
                        if (waitIsOver(next, token)) {
                            waiting.remove(next);
                            next.stage.setNote(null);
                            startStage(next.stage, token);
                        }
                    } catch (RuntimeException e) {
                        waiting.remove(next);
                        next.stage.setNote(null);
                        failures.add(e.getMessage());
                    }
                }
            } finally {
                for (PendingStart pending : waiting)
                    pending.stage.setNote(null);
            }
            waitForPipelines(group, token, failures);
            if (!failures.isEmpty())
                throw new IllegalStateException(failureText(failures));
        }

        /**
         * Starts the wait a stage asks for before it starts: a fixed delay, or
         * until no run is active on its branch ({@code main} when it has none).
         * The stage shows as running meanwhile, with a note saying what it
         * waits for.
         *
         * @param stage the stage about to start
         * @param token the GitHub token to authenticate with
         * @return the wait, or {@code null} when the stage doesn't wait
         */
        private PendingStart beginWait(InternalWorkflowStageActiveDomain stage, String token) {
            InternalWorkflowStageActiveDomain.WaitMode mode = stage.getWaitMode();
            if (mode == null || mode == InternalWorkflowStageActiveDomain.WaitMode.NONE)
                return null;

            Duration wait = waitOf(stage);
            Instant now = clock.instant();
            stage.setStatus(StageStatus.RUNNING);
            if (mode == InternalWorkflowStageActiveDomain.WaitMode.DELAY) {
                stage.setNote("Waiting " + wait.toSeconds() + " s before starting");
                return new PendingStart(stage, wait, false, now.plus(pacing.waitTimeout()), now.plus(wait));
            }

            try {
                Instant firstCheck = now.plus(nextIdleCheckIn(wait, token));
                stage.setNote("Waiting " + wait.toSeconds() + " s before checking the runs on " + waitBranchOf(stage));
                return new PendingStart(stage, wait, true, now.plus(pacing.waitTimeout()), firstCheck);
            } catch (RuntimeException e) {
                stage.finish(StageStatus.FAILED, e.getMessage(), clock.instant());
                throw e;
            }
        }

        /**
         * Handles a wait that is due: a delay is over; a wait until idle
         * checks the runs on the branch, and is over once {@code IDLE_CHECKS}
         * checks in a row found none (a check GitHub doesn't answer doesn't
         * count as idle); otherwise it is due again a wait later.
         *
         * @param pending the wait that is due
         * @param token   the GitHub token to authenticate with
         * @return {@code true} when the stage can start now
         * @throws IllegalStateException if the branch isn't idle within the
         *                               wait timeout (the stage is marked failed)
         */
        private boolean waitIsOver(PendingStart pending, String token) {
            if (!pending.untilIdle)
                return true;

            InternalWorkflowStageActiveDomain stage = pending.stage;
            String owner = stage.getRepository().getOwner();
            String name = stage.getRepository().getName();
            String branch = waitBranchOf(stage);
            try {
                List<WorkflowRunAPI> active = gitHubClient.getActiveRuns(owner, name, branch, token);
                if (active == null) {
                    pending.idleChecks = 0;
                    stage.setNote("Couldn't check the runs on " + branch + ", trying again");
                } else if (active.isEmpty()) {
                    if (++pending.idleChecks >= IDLE_CHECKS) {
                        log.debug("Branch {} of {}/{} is idle", branch, owner, name);
                        return true;
                    }
                    stage.setNote("No run active on " + branch + ", checking once more");
                } else {
                    pending.idleChecks = 0;
                    stage.setNote("Waiting for " + active.size() + " run(s) on " + branch + " to finish");
                }

                if (!clock.instant().isBefore(pending.deadline))
                    throw new IllegalStateException("Runs still active on " + branch + " of " + owner + "/" + name
                            + " after " + pacing.waitTimeout().toMinutes() + " min");
                pending.dueAt = clock.instant().plus(nextIdleCheckIn(pending.wait, token));
                return false;
            } catch (RuntimeException e) {
                stage.finish(StageStatus.FAILED, e.getMessage(), clock.instant());
                throw e;
            }
        }

        /**
         * Starts a stage: a commit is made and ends it; a pipeline is
         * dispatched and stays running until its run completes.
         *
         * @param stage the stage
         * @param token the GitHub token to authenticate with
         * @throws IllegalStateException if the stage can't be executed (the
         *                               stage is marked failed)
         */
        private void startStage(InternalWorkflowStageActiveDomain stage, String token) {
            stage.setStartedAt(clock.instant());
            stage.setStatus(StageStatus.RUNNING);
            try {
                if (stage.getTask() == InternalWorkflowStageActiveDomain.StageTask.COMMIT) {
                    executeCommitStage(stage, token);
                    stage.finish(StageStatus.SUCCEEDED, null, clock.instant());
                } else if (stage.getTask() == InternalWorkflowStageActiveDomain.StageTask.WORKFLOW) {
                    executeWorkflowStage(stage, token);
                } else if (stage.getTask() == InternalWorkflowStageActiveDomain.StageTask.BRANCH) {
                    executeBranchStage(stage, token);
                    stage.finish(StageStatus.SUCCEEDED, null, clock.instant());
                } else {
                    throw new IllegalStateException("Stage " + stage.getIndex() + " has no task");
                }
            } catch (RuntimeException e) {
                stage.finish(StageStatus.FAILED, e.getMessage(), clock.instant());
                throw e;
            }
        }

        /**
         * Follows the group's dispatched pipelines on GitHub until every run
         * has ended, checking at the pace set by {@link Pacing}. A run that
         * doesn't succeed marks its stage failed and the others are still
         * followed.
         *
         * @param group    the group's stages
         * @param token    the GitHub token to authenticate with
         * @param failures where the errors of the stages that fail are added
         * @throws InterruptedException if the workflow is stopped
         */
        private void waitForPipelines(List<InternalWorkflowStageActiveDomain> group, String token, List<String> failures)
                throws InterruptedException {
            List<InternalWorkflowStageActiveDomain> running = new ArrayList<>(group.stream()
                    .filter(stage -> stage.getStatus() == StageStatus.RUNNING)
                    .toList());
            if (running.isEmpty())
                return;

            sleeper.sleep(pacing.firstCheck());
            while (true) {
                checkStopped();
                Iterator<InternalWorkflowStageActiveDomain> stages = running.iterator();
                while (stages.hasNext()) {
                    InternalWorkflowStageActiveDomain stage = stages.next();
                    boolean succeeded;
                    try {
                        succeeded = checkPipeline(stage, token);
                    } catch (RuntimeException e) {
                        stage.finish(StageStatus.FAILED, e.getMessage(), clock.instant());
                        failures.add(e.getMessage());
                        stages.remove();
                        continue;
                    }
                    if (succeeded) {
                        stage.finish(StageStatus.SUCCEEDED, null, clock.instant());
                        stages.remove();
                    }
                }
                if (running.isEmpty())
                    return;
                sleeper.sleep(nextCheckIn(token));
            }
        }

        /**
         * Throws when the user asked to stop, so the run ends before its next
         * step.
         *
         * @throws InterruptedException if a stop was asked
         */
        private void checkStopped() throws InterruptedException {
            if (stopRequested)
                throw new InterruptedException("Stopped");
        }

        /**
         * Marks the stages still running as stopped (the run no longer
         * follows them, but GitHub may still finish their runs), and the ones
         * that never started as cancelled.
         */
        private void endUnfinishedStages() {
            for (InternalWorkflowStageActiveDomain stage : domain.getStages()) {
                if (stage.getStatus() == StageStatus.RUNNING)
                    stage.finish(StageStatus.STOPPED, null, clock.instant());
                else if (stage.getStatus() == StageStatus.WAITING)
                    stage.finish(StageStatus.CANCELLED, null, clock.instant());
            }
        }

    }

}
