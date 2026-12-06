package com.polemon.github_manager.service;

import com.polemon.api_lib.persistence.exception.PersistenceException;
import com.polemon.github_manager.client.GitHubClient;
import com.polemon.github_manager.exceptions.InvalidWorkflowException;
import com.polemon.github_manager.model.dto.InternalWorkflowActiveDTO;
import com.polemon.github_manager.model.dto.InternalWorkflowDTO;
import com.polemon.github_manager.model.dto.InternalWorkflowStageActiveDTO;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO.CommitOperation;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO.RunMode;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO.StageTask;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO.VersionPart;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO.WaitMode;
import com.polemon.github_manager.model.dto.RepositoryDTO;
import com.polemon.github_manager.model.dto.api.CreateBranchAPI;
import com.polemon.github_manager.model.dto.api.FileContentAPI;
import com.polemon.github_manager.model.dto.api.MergeAPI;
import com.polemon.github_manager.model.dto.api.RateLimitAPI;
import com.polemon.github_manager.model.dto.api.WorkflowRunAPI;
import com.polemon.github_manager.model.entity.InternalWorkflowEntity;
import com.polemon.github_manager.model.entity.InternalWorkflowStageEntity;
import com.polemon.github_manager.repository.WorkflowRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class WorkflowServiceTest {

    private static final Instant START = Instant.parse("2026-11-11T10:00:00Z");

    private static final String URL = "https://github.com/polemonLX/auth/actions/workflows/release.yml";

    private static final WorkflowService.Pacing PACING = new WorkflowService.Pacing(
            Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(2), 500, Duration.ofMinutes(5), Duration.ofHours(1));

    private final WorkflowRepository workflowRepository = mock(WorkflowRepository.class);
    private final GitHubClient gitHubClient = mock(GitHubClient.class);
    private final AuthService authService = mock(AuthService.class);

    private final MovingClock clock = new MovingClock();
    private final List<Runnable> queued = new ArrayList<>();
    private final List<Duration> sleeps = new ArrayList<>();
    private Runnable onSleep = () -> {
    };

    private final WorkflowService workflowService = new WorkflowService(workflowRepository, gitHubClient, authService,
            PACING, queued::add, this::sleep, clock);

    @BeforeEach
    void setUp() {
        when(authService.getGithubToken("u1")).thenReturn("t1");
        when(gitHubClient.dispatchWorkflow(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        when(gitHubClient.updateFileContent(anyString(), anyString(), anyString(), any(), any(), anyString(), any(), anyString())).thenReturn(true);
    }

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    @Test
    void saveWorkflowStoresItForTheUser() {
        workflowService.saveWorkflow("u1", workflow("release"));

        ArgumentCaptor<InternalWorkflowEntity> created = ArgumentCaptor.forClass(InternalWorkflowEntity.class);
        verify(authService).ensureUser("u1");
        verify(workflowRepository).create(created.capture());
        assertNotNull(created.getValue().getId());
        assertEquals("u1", created.getValue().getUserId());
        assertEquals("release", created.getValue().getName());
        assertEquals("polemonLX", created.getValue().getStages().getFirst().getRepository().getOwner());
    }

    @Test
    void saveWorkflowRejectsANameTheUserAlreadyUses() {
        doThrow(new PersistenceException(PersistenceException.Reason.DUPLICATE, "duplicate", null))
                .when(workflowRepository).create(any());

        assertThrows(IllegalArgumentException.class, () -> workflowService.saveWorkflow("u1", workflow("release")));
    }

    @Test
    void saveWorkflowPropagatesOtherStorageFailures() {
        doThrow(new PersistenceException("down")).when(workflowRepository).create(any());

        assertThrows(PersistenceException.class, () -> workflowService.saveWorkflow("u1", workflow("release")));
    }

    @Test
    void saveWorkflowNeedsANameAndStages() {
        assertThrows(IllegalArgumentException.class, () -> workflowService.saveWorkflow("u1", new InternalWorkflowDTO(" ", List.of(pipeline()))));
        assertThrows(IllegalArgumentException.class, () -> workflowService.saveWorkflow("u1", new InternalWorkflowDTO("release", List.of())));
        verify(workflowRepository, never()).create(any());
    }

    @Test
    void getWorkflowsListsTheUsersWorkflows() {
        when(workflowRepository.findByUser("u1")).thenReturn(List.of(stored("w1", "release")));

        List<InternalWorkflowDTO> workflows = workflowService.getWorkflows("u1");

        assertEquals(1, workflows.size());
        assertEquals("release", workflows.getFirst().getName());
        assertEquals("auth", workflows.getFirst().getStages().getFirst().getRepository().getName());
        assertTrue(workflowService.getWorkflows("u2").isEmpty());
    }

    @Test
    void updateWorkflowReplacesTheStagesOfTheUsersWorkflow() {
        InternalWorkflowEntity stored = stored("w1", "release");
        stored.setStages(List.of());
        when(workflowRepository.findByUser("u1")).thenReturn(List.of(stored));

        workflowService.updateWorkflow("u1", workflow("release"));
        workflowService.updateWorkflow("u1", workflow("unknown"));

        assertEquals(1, stored.getStages().size());
        verify(workflowRepository).update(stored);
    }

    @Test
    void updateWorkflowNeedsAName() {
        assertThrows(IllegalArgumentException.class, () -> workflowService.updateWorkflow("u1", null));
        assertThrows(IllegalArgumentException.class, () -> workflowService.updateWorkflow("u1", new InternalWorkflowDTO(null, List.of())));
        assertThrows(IllegalArgumentException.class, () -> workflowService.updateWorkflow("u1", new InternalWorkflowDTO(" ", List.of())));
    }

    @Test
    void deleteWorkflowDeletesOnlyTheUsersWorkflowWithThatName() {
        when(workflowRepository.findByUser("u1")).thenReturn(List.of(stored("w1", "release"), stored("w2", "deploy")));

        workflowService.deleteWorkflow("u1", "release");
        workflowService.deleteWorkflow("u1", "unknown");

        verify(workflowRepository).deleteById("w1");
        verify(workflowRepository, never()).deleteById("w2");
        assertThrows(IllegalArgumentException.class, () -> workflowService.deleteWorkflow("u1", null));
        assertThrows(IllegalArgumentException.class, () -> workflowService.deleteWorkflow("u1", " "));
    }

    @Test
    void startWorkflowNeedsAWorkflowTheUserHasWithStages() {
        when(workflowRepository.findByUser("u2")).thenReturn(List.of(stored("w1", "release")));

        assertThrows(InvalidWorkflowException.class, () -> workflowService.startWorkflow("u1", workflow("release")));
        assertThrows(InvalidWorkflowException.class, () -> workflowService.startWorkflow("u1", null));
        assertThrows(InvalidWorkflowException.class, () -> workflowService.startWorkflow("u1", new InternalWorkflowDTO(null, List.of())));
        assertThrows(InvalidWorkflowException.class, () -> workflowService.startWorkflow("u1", new InternalWorkflowDTO(" ", List.of())));
        assertThrows(InvalidWorkflowException.class, () -> workflowService.startWorkflow("u2", new InternalWorkflowDTO("release", null)));
        assertThrows(InvalidWorkflowException.class, () -> workflowService.startWorkflow("u2", new InternalWorkflowDTO("release", List.of())));
        assertTrue(queued.isEmpty());
    }

    @Test
    void aStartedWorkflowWaitsUntilItsThreadRunsAndIsListedPerUser() throws InvalidWorkflowException {
        storedFor("u1", "release");

        workflowService.startWorkflow("u1", workflow("release"));

        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("release", run.getWorkflowName());
        assertEquals("waiting", run.getStatus());
        assertTrue(run.isActive());
        assertEquals(1, run.getStageCount());
        assertNull(run.getStartedAtText());
        assertEquals("waiting", run.getStages().getFirst().getStatus());
        assertEquals(1, run.getNextStages().size());
        assertTrue(run.getCurrentStages().isEmpty());
        assertTrue(workflowService.getInternalWorkflowActiveList("u2").isEmpty());
        verifyNoInteractions(gitHubClient);
    }

    @Test
    void stagesRunInGroupsAndPipelinesAreFollowedUntilTheyComplete() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO commit = commit(CommitOperation.SET_FILE_CONTENT, "VERSION");
        commit.setCommitContent("1.0.1");
        InternalWorkflowStageDTO release = pipeline();
        release.setRunMode(RunMode.WITH_PREVIOUS);
        InternalWorkflowStageDTO after = commit(CommitOperation.SET_FILE_CONTENT, "NEXT");
        after.setCommitContent("next");
        after.setRunMode(RunMode.AFTER_PREVIOUS_FINISHES);
        when(gitHubClient.findDispatchedRun(eq("polemonLX"), eq("auth"), eq("release.yml"), eq("main"), any(), eq("t1")))
                .thenReturn(run(7, "in_progress", null));
        when(gitHubClient.getRun("polemonLX", "auth", 7, "t1")).thenReturn(null, run(7, "completed", "success"));
        when(gitHubClient.getRateLimit("t1")).thenReturn(null, new RateLimitAPI(4000, 5000, START));

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(commit, release, after)));
        runQueued();

        InOrder order = inOrder(gitHubClient);
        order.verify(gitHubClient).updateFileContent("polemonLX", "auth", "VERSION", null, "1.0.1", "Update VERSION", null, "t1");
        order.verify(gitHubClient).dispatchWorkflow("polemonLX", "auth", "release.yml", "main", "t1");
        order.verify(gitHubClient).findDispatchedRun("polemonLX", "auth", "release.yml", "main", START.minusSeconds(10), "t1");
        order.verify(gitHubClient, times(2)).getRun("polemonLX", "auth", 7, "t1");
        order.verify(gitHubClient).updateFileContent("polemonLX", "auth", "NEXT", null, "next", "Update NEXT", null, "t1");
        assertEquals(List.of(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(30)), sleeps);

        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("succeeded", run.getStatus());
        assertFalse(run.isActive());
        assertNull(run.getError());
        assertNotNull(run.getStartedAtText());
        assertNotNull(run.getFinishedAtText());
        assertEquals(List.of("succeeded", "succeeded", "succeeded"), run.getStages().stream().map(InternalWorkflowStageActiveDTO::getStatus).toList());
        assertEquals(List.of(false, true, false), run.getStages().stream().map(InternalWorkflowStageActiveDTO::isParallel).toList());
        assertEquals("https://github.com/polemonLX/auth/actions/runs/7", run.getStages().get(1).getRunUrl());
        assertEquals("polemonLX/auth - Pipeline", run.getStages().get(1).getTitle());
        assertNotNull(run.getStages().get(1).getStartedAt());
        assertTrue(run.getCurrentStages().isEmpty());
        assertTrue(run.getNextStages().isEmpty());
    }

    @Test
    void aFailedPipelineLetsItsGroupFinishThenFailsTheRunAndCancelsTheLaterGroups() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO first = pipeline();
        InternalWorkflowStageDTO parallel = pipeline();
        parallel.setWorkflowUrl("ci.yml");
        parallel.setTargetBranch("dev");
        parallel.setRunMode(RunMode.WITH_PREVIOUS);
        InternalWorkflowStageDTO after = commit(CommitOperation.SET_FILE_CONTENT, "NEXT");
        after.setRunMode(RunMode.AFTER_PREVIOUS_FINISHES);
        when(gitHubClient.findDispatchedRun(eq("polemonLX"), eq("auth"), eq("release.yml"), eq("main"), any(), eq("t1")))
                .thenReturn(run(7, "completed", "failure"));
        when(gitHubClient.findDispatchedRun(eq("polemonLX"), eq("auth"), eq("ci.yml"), eq("dev"), any(), eq("t1")))
                .thenReturn(run(8, "in_progress", null));
        when(gitHubClient.getRun("polemonLX", "auth", 8, "t1")).thenReturn(run(8, "completed", "success"));

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(first, parallel, after)));
        runQueued();

        verify(gitHubClient).dispatchWorkflow("polemonLX", "auth", "ci.yml", "dev", "t1");
        verify(gitHubClient).getRun("polemonLX", "auth", 8, "t1");
        verify(gitHubClient, never()).updateFileContent(anyString(), anyString(), anyString(), any(), any(), anyString(), any(), anyString());
        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("failed", run.getStatus());
        assertEquals("Pipeline release.yml on polemonLX/auth ended with failure", run.getError());
        assertEquals(List.of("failed", "succeeded", "cancelled"), run.getStages().stream().map(InternalWorkflowStageActiveDTO::getStatus).toList());
        assertEquals("Pipeline release.yml on polemonLX/auth ended with failure", run.getStages().getFirst().getError());
        assertEquals(Map.of("release", List.of(0, 2)), workflowService.getStagesToRetry("u1"));
    }

    @Test
    void aStageThatFailsToStartLetsTheRestOfItsGroupStartAndSeveralFailuresAreCounted() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO broken = commit(CommitOperation.SET_FILE_CONTENT, "A");
        InternalWorkflowStageDTO fine = commit(CommitOperation.SET_FILE_CONTENT, "B");
        fine.setRunMode(RunMode.WITH_PREVIOUS);
        InternalWorkflowStageDTO alsoBroken = commit(CommitOperation.SET_FILE_CONTENT, "C");
        alsoBroken.setRunMode(RunMode.WITH_PREVIOUS);
        when(gitHubClient.updateFileContent(anyString(), anyString(), eq("A"), any(), any(), anyString(), any(), anyString())).thenReturn(false);
        when(gitHubClient.updateFileContent(anyString(), anyString(), eq("C"), any(), any(), anyString(), any(), anyString())).thenReturn(false);

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(broken, fine, alsoBroken)));
        runQueued();

        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("failed", run.getStatus());
        assertEquals("Failed to commit A to polemonLX/auth (and 1 more failed stage(s))", run.getError());
        assertEquals(List.of("failed", "succeeded", "failed"), run.getStages().stream().map(InternalWorkflowStageActiveDTO::getStatus).toList());
    }

    @Test
    void skippedStagesDontRunButStillMarkWhereTheirGroupStarts() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO skippedFirst = commit(CommitOperation.SET_FILE_CONTENT, "A");
        skippedFirst.setSkip(true);
        InternalWorkflowStageDTO withIt = commit(CommitOperation.SET_FILE_CONTENT, "B");
        withIt.setRunMode(RunMode.WITH_PREVIOUS);
        InternalWorkflowStageDTO skippedGroup = commit(CommitOperation.SET_FILE_CONTENT, "C");
        skippedGroup.setRunMode(RunMode.AFTER_PREVIOUS_FINISHES);
        skippedGroup.setSkip(true);
        InternalWorkflowStageDTO last = commit(CommitOperation.SET_FILE_CONTENT, "D");
        last.setSkip(false);

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(skippedFirst, withIt, skippedGroup, last)));
        assertEquals(List.of("skipped", "waiting", "skipped", "waiting"),
                only("u1").getStages().stream().map(InternalWorkflowStageActiveDTO::getStatus).toList());
        runQueued();

        verify(gitHubClient, never()).updateFileContent(anyString(), anyString(), eq("A"), any(), any(), anyString(), any(), anyString());
        verify(gitHubClient, never()).updateFileContent(anyString(), anyString(), eq("C"), any(), any(), anyString(), any(), anyString());
        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("succeeded", run.getStatus());
        assertEquals(List.of("skipped", "succeeded", "skipped", "succeeded"), run.getStages().stream().map(InternalWorkflowStageActiveDTO::getStatus).toList());
        assertTrue(workflowService.getStagesToRetry("u1").isEmpty());
    }

    @Test
    void aRunWithEveryStageSkippedIsRefused() {
        storedFor("u1", "release");
        InternalWorkflowStageDTO skipped = pipeline();
        skipped.setSkip(true);

        InvalidWorkflowException refused = assertThrows(InvalidWorkflowException.class,
                () -> workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(skipped))));

        assertEquals("Pick at least one stage to run", refused.getMessage());
        assertTrue(queued.isEmpty());
    }

    @Test
    void onlyEndedRunsHaveStagesToRetry() throws InvalidWorkflowException {
        storedFor("u1", "release");

        workflowService.startWorkflow("u1", workflow("release"));

        assertTrue(workflowService.getStagesToRetry("u1").isEmpty());
        assertTrue(workflowService.getStagesToRetry("u2").isEmpty());
    }

    @Test
    void aRunThatNeverShowsUpFailsAfterTheLookupTimeoutCheckingSlowlyWhenCallsRunLow() throws InvalidWorkflowException {
        storedFor("u1", "release");
        when(gitHubClient.getRateLimit("t1")).thenReturn(new RateLimitAPI(100, 5000, START));

        workflowService.startWorkflow("u1", workflow("release"));
        runQueued();

        assertEquals(List.of(Duration.ofSeconds(10), Duration.ofMinutes(2), Duration.ofMinutes(2), Duration.ofMinutes(2)), sleeps);
        verify(gitHubClient, times(4)).findDispatchedRun(anyString(), anyString(), anyString(), anyString(), any(), anyString());
        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("failed", run.getStatus());
        assertEquals("No run of release.yml showed up on polemonLX/auth", run.getError());
    }

    @Test
    void stoppingWhileFollowingAPipelineStopsTheRun() throws InvalidWorkflowException {
        storedFor("u1", "release");
        when(gitHubClient.findDispatchedRun(anyString(), anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(run(7, "queued", null));
        onSleep = () -> {
            if (sleeps.size() == 2)
                workflowService.stopWorkflow("u1", "release");
        };

        workflowService.startWorkflow("u1", workflow("release"));
        runQueued();

        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("stopped", run.getStatus());
        assertEquals("Stopped by the user", run.getError());
        assertEquals("stopped", run.getStages().getFirst().getStatus());
        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test
    void stoppingBetweenStagesStopsBeforeTheNextOne() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO first = commit(CommitOperation.SET_FILE_CONTENT, "A");
        InternalWorkflowStageDTO second = commit(CommitOperation.SET_FILE_CONTENT, "B");
        second.setRunMode(RunMode.WITH_PREVIOUS);
        when(gitHubClient.updateFileContent(anyString(), anyString(), eq("A"), any(), any(), anyString(), any(), anyString())).thenAnswer(call -> {
            workflowService.stopWorkflow("u1", "release");
            Thread.interrupted();
            return true;
        });

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(first, second)));
        runQueued();

        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("stopped", run.getStatus());
        assertEquals(List.of("succeeded", "cancelled"), run.getStages().stream().map(InternalWorkflowStageActiveDTO::getStatus).toList());
        assertEquals(Map.of("release", List.of(1)), workflowService.getStagesToRetry("u1"));
    }

    @Test
    void aWorkflowStoppedBeforeItsThreadRunsNeverStarts() throws InvalidWorkflowException {
        storedFor("u1", "release");

        workflowService.startWorkflow("u1", workflow("release"));
        workflowService.stopWorkflow("u1", "release");
        runQueued();

        assertEquals("stopped", only("u1").getStatus());
        verifyNoInteractions(gitHubClient);
    }

    @Test
    void aRunningWorkflowCantStartAgainNorBeDismissedButAnEndedOneCan() throws InvalidWorkflowException {
        storedFor("u1", "release", "deploy");
        workflowService.startWorkflow("u1", workflow("release"));
        workflowService.startWorkflow("u1", workflow("deploy"));

        assertThrows(InvalidWorkflowException.class, () -> workflowService.startWorkflow("u1", workflow("release")));
        assertFalse(workflowService.dismissWorkflow("u1", "release"));
        assertFalse(workflowService.dismissWorkflow("u1", "unknown"));
        workflowService.stopWorkflow("u1", "unknown");

        runQueued();
        workflowService.stopWorkflow("u1", "release");
        assertEquals("failed", only("u1", "release").getStatus());

        workflowService.startWorkflow("u1", workflow("release"));
        assertEquals(List.of("deploy", "release"), workflowService.getInternalWorkflowActiveList("u1").stream()
                .map(InternalWorkflowActiveDTO::getWorkflowName).toList());
        runQueued();

        assertTrue(workflowService.dismissWorkflow("u1", "release"));
        assertEquals(List.of("deploy"), workflowService.getInternalWorkflowActiveList("u1").stream()
                .map(InternalWorkflowActiveDTO::getWorkflowName).toList());
    }

    @Test
    void aStageWithoutATaskFailsTheRun() throws InvalidWorkflowException {
        InternalWorkflowStageDTO stage = new InternalWorkflowStageDTO();
        stage.setRepository(new RepositoryDTO("polemonLX", "auth"));

        InternalWorkflowActiveDTO run = runOne(stage);

        assertEquals("failed", run.getStatus());
        assertEquals("Stage 0 has no task", run.getError());
        assertEquals("polemonLX/auth", run.getStages().getFirst().getTitle());
    }

    @Test
    void pipelineStagesNeedARepositoryAWorkflowFileAndAnAcceptedDispatch() throws InvalidWorkflowException {
        InternalWorkflowStageDTO noRepository = pipeline();
        noRepository.setRepository(null);
        assertEquals("Pipeline stage has no repository", runOne(noRepository).getError());

        InternalWorkflowStageDTO noUrl = pipeline();
        noUrl.setWorkflowUrl(" ");
        assertEquals("Pipeline stage has no workflow URL", runOne(noUrl).getError());

        InternalWorkflowStageDTO nullUrl = pipeline();
        nullUrl.setWorkflowUrl(null);
        assertEquals("Pipeline stage has no workflow URL", runOne(nullUrl).getError());

        InternalWorkflowStageDTO folder = pipeline();
        folder.setWorkflowUrl("https://github.com/polemonLX/auth/actions/");
        assertEquals("Cannot extract workflow file name from: https://github.com/polemonLX/auth/actions/", runOne(folder).getError());

        when(gitHubClient.dispatchWorkflow(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(false);
        InternalWorkflowStageDTO refused = pipeline();
        refused.setTargetBranch(" ");
        assertEquals("Failed to dispatch pipeline release.yml on polemonLX/auth", runOne(refused).getError());
        verify(gitHubClient).dispatchWorkflow("polemonLX", "auth", "release.yml", "main", "t1");
    }

    @Test
    void commitStagesNeedARepositoryAnOperationAndAFile() throws InvalidWorkflowException {
        InternalWorkflowStageDTO noRepository = commit(CommitOperation.SET_FILE_CONTENT, "A");
        noRepository.setRepository(null);
        assertEquals("Commit stage has no repository", runOne(noRepository).getError());

        assertEquals("Commit stage has no commit operation", runOne(commit(null, "A")).getError());
        assertEquals("Commit stage has no file path", runOne(commit(CommitOperation.SET_FILE_CONTENT, null)).getError());
        assertEquals("Commit stage has no file path", runOne(commit(CommitOperation.FIND_AND_REPLACE_REGEX, " ")).getError());
        assertEquals("File not found: pom.xml in polemonLX/auth", runOne(commit(CommitOperation.BUMP_MAVEN_VERSION, null)).getError());
        assertEquals("File not found: A in polemonLX/auth", runOne(commit(CommitOperation.FIND_AND_REPLACE_REGEX, "A")).getError());

        when(gitHubClient.updateFileContent(anyString(), anyString(), anyString(), any(), any(), anyString(), any(), anyString())).thenReturn(false);
        assertEquals("Failed to commit A to polemonLX/auth", runOne(commit(CommitOperation.SET_FILE_CONTENT, "A")).getError());
    }

    @Test
    void commitStagesChangeTheFileOnTheTargetBranchWithTheGivenMessage() throws InvalidWorkflowException {
        when(gitHubClient.getFileContent("polemonLX", "auth", "README.md", "dev", "t1"))
                .thenReturn(new FileContentAPI("README.md", "sha1", "version 1.0 and 1.0"));
        InternalWorkflowStageDTO replace = commit(CommitOperation.FIND_AND_REPLACE_REGEX, "README.md");
        replace.setTargetBranch("dev");
        replace.setCommitFindRegex("1\\.0");
        replace.setCommitContent("2.0");
        replace.setCommitMessage("Release 2.0");

        assertEquals("succeeded", runOne(replace).getStatus());

        verify(gitHubClient).updateFileContent("polemonLX", "auth", "README.md", "dev", "version 2.0 and 2.0", "Release 2.0", "sha1", "t1");
    }

    @Test
    void mavenBumpsChangeTheProjectVersionNotTheParent() throws InvalidWorkflowException {
        String pom = "<project><parent><version>9.9.9</version></parent><version>1.2.3-SNAPSHOT</version></project>";
        when(gitHubClient.getFileContent("polemonLX", "auth", "pom.xml", null, "t1")).thenReturn(new FileContentAPI("pom.xml", "sha", pom));

        for (VersionPart part : new VersionPart[]{null, VersionPart.PATCH, VersionPart.MINOR, VersionPart.MAJOR}) {
            InternalWorkflowStageDTO bump = commit(CommitOperation.BUMP_MAVEN_VERSION, null);
            bump.setVersionPart(part);
            assertEquals("succeeded", runOne(bump).getStatus(), String.valueOf(part));
        }

        verify(gitHubClient, times(2)).updateFileContent(eq("polemonLX"), eq("auth"), eq("pom.xml"), isNull(),
                eq("<project><parent><version>9.9.9</version></parent><version>1.2.4-SNAPSHOT</version></project>"), anyString(), eq("sha"), eq("t1"));
        verify(gitHubClient).updateFileContent(eq("polemonLX"), eq("auth"), eq("pom.xml"), isNull(),
                eq("<project><parent><version>9.9.9</version></parent><version>1.3.0-SNAPSHOT</version></project>"), anyString(), eq("sha"), eq("t1"));
        verify(gitHubClient).updateFileContent(eq("polemonLX"), eq("auth"), eq("pom.xml"), isNull(),
                eq("<project><parent><version>9.9.9</version></parent><version>2.0.0-SNAPSHOT</version></project>"), anyString(), eq("sha"), eq("t1"));
    }

    @Test
    void aMavenBumpWithoutAProjectVersionFails() throws InvalidWorkflowException {
        when(gitHubClient.getFileContent(anyString(), anyString(), eq("pom.xml"), any(), anyString()))
                .thenReturn(new FileContentAPI("pom.xml", "sha", "<project><parent><version>1.0.0</version></parent></project>"));
        InternalWorkflowStageDTO bump = commit(CommitOperation.BUMP_MAVEN_VERSION, " ");

        assertEquals("No Maven version found to bump", runOne(bump).getError());

        when(gitHubClient.getFileContent(anyString(), anyString(), eq("pom.xml"), any(), anyString()))
                .thenReturn(new FileContentAPI("pom.xml", "sha", "<project><version>x</version></project>"));
        assertEquals("No Maven version found to bump", runOne(commit(CommitOperation.BUMP_MAVEN_VERSION, null)).getError());
    }

    @Test
    void stageDetailsDescribeWhatEachStageDoes() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO bump = commit(CommitOperation.BUMP_MAVEN_VERSION, null);
        bump.setTargetBranch("dev");
        InternalWorkflowStageDTO replace = commit(CommitOperation.FIND_AND_REPLACE_REGEX, "README.md");
        replace.setCommitFindRegex("a+");
        InternalWorkflowStageDTO set = commit(CommitOperation.SET_FILE_CONTENT, "VERSION");
        InternalWorkflowStageDTO pipeline = pipeline();
        pipeline.setTargetBranch("");
        InternalWorkflowStageDTO bare = commit(null, null);
        bare.setRepository(null);
        bare.setTargetBranch("main");
        InternalWorkflowStageDTO empty = new InternalWorkflowStageDTO();

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(bump, replace, set, pipeline, bare, empty)));

        List<InternalWorkflowStageActiveDTO> stages = only("u1").getStages();
        assertEquals(List.of("bump Maven version on dev", "replace /a+/ in README.md", "set content of VERSION",
                "pipeline: " + URL, "on main", ""), stages.stream().map(InternalWorkflowStageActiveDTO::getDetails).toList());
        assertEquals(List.of("polemonLX/auth - Commit", "polemonLX/auth - Commit", "polemonLX/auth - Commit",
                "polemonLX/auth - Pipeline", "Commit", ""), stages.stream().map(InternalWorkflowStageActiveDTO::getTitle).toList());
    }

    @Test
    void theFirstStageIsNeverParallel() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO first = pipeline();
        first.setRunMode(RunMode.WITH_PREVIOUS);

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(first)));

        assertFalse(only("u1").getStages().getFirst().isParallel());
    }

    @Test
    void updateWorkflowRenamesTheWorkflowFoundByItsOriginalName() {
        InternalWorkflowEntity release = stored("w1", "release");
        when(workflowRepository.findByUser("u1")).thenReturn(List.of(release, stored("w2", "deploy")));
        InternalWorkflowDTO renamed = workflow("release-2");
        renamed.setOriginalName("release");

        workflowService.updateWorkflow("u1", renamed);

        assertEquals("release-2", release.getName());
        verify(workflowRepository).update(release);
    }

    @Test
    void updateWorkflowRefusesANameAnotherWorkflowUses() {
        InternalWorkflowEntity release = stored("w1", "release");
        when(workflowRepository.findByUser("u1")).thenReturn(List.of(release, stored("w2", "deploy")));
        InternalWorkflowDTO renamed = workflow("deploy");
        renamed.setOriginalName("release");

        assertEquals("A workflow named 'deploy' already exists",
                assertThrows(IllegalArgumentException.class, () -> workflowService.updateWorkflow("u1", renamed)).getMessage());
        assertEquals("release", release.getName());
        verify(workflowRepository, never()).update(any());
    }

    @Test
    void updateWorkflowWithABlankOriginalNameOrAnUnknownOneKeepsToTheName() {
        InternalWorkflowEntity release = stored("w1", "release");
        when(workflowRepository.findByUser("u1")).thenReturn(List.of(release));
        InternalWorkflowDTO blank = workflow("release");
        blank.setOriginalName(" ");
        InternalWorkflowDTO unknown = workflow("other");
        unknown.setOriginalName("gone");

        workflowService.updateWorkflow("u1", blank);
        workflowService.updateWorkflow("u1", unknown);

        assertEquals("release", release.getName());
        verify(workflowRepository).update(release);
    }

    @Test
    void updateWorkflowTurnsADuplicateIntoARefusalAndPropagatesOtherFailures() {
        when(workflowRepository.findByUser("u1")).thenAnswer(call -> List.of(stored("w1", "release")));
        InternalWorkflowDTO renamed = workflow("deploy");
        renamed.setOriginalName("release");
        doThrow(new PersistenceException(PersistenceException.Reason.DUPLICATE, "duplicate", null))
                .doThrow(new PersistenceException("down"))
                .when(workflowRepository).update(any());

        assertThrows(IllegalArgumentException.class, () -> workflowService.updateWorkflow("u1", renamed));
        assertThrows(PersistenceException.class, () -> workflowService.updateWorkflow("u1", renamed));
    }

    @Test
    void updateWorkflowNeedsStages() {
        assertThrows(IllegalArgumentException.class, () -> workflowService.updateWorkflow("u1", new InternalWorkflowDTO("release", null)));
        assertThrows(IllegalArgumentException.class, () -> workflowService.updateWorkflow("u1", new InternalWorkflowDTO("release", List.of())));
        verify(workflowRepository, never()).update(any());
    }

    @Test
    void waitsMustBeFromFiveSecondsToAnHour() {
        storedFor("u1", "release");
        InternalWorkflowStageDTO tooShort = waiting(pipeline(), WaitMode.DELAY, 4);
        InternalWorkflowStageDTO tooLong = waiting(pipeline(), WaitMode.UNTIL_IDLE, 3601);

        assertEquals("A wait must be between 5 and 3600 seconds", assertThrows(IllegalArgumentException.class,
                () -> workflowService.saveWorkflow("u1", new InternalWorkflowDTO("release", List.of(tooShort)))).getMessage());
        assertThrows(IllegalArgumentException.class, () -> workflowService.updateWorkflow("u1", new InternalWorkflowDTO("release", List.of(tooLong))));
        assertEquals("A wait must be between 5 and 3600 seconds", assertThrows(InvalidWorkflowException.class,
                () -> workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(tooShort)))).getMessage());
        verify(workflowRepository, never()).create(any());
        verify(workflowRepository, never()).update(any());

        workflowService.saveWorkflow("u1", new InternalWorkflowDTO("ok", List.of(
                waiting(pipeline(), WaitMode.NONE, 1), waiting(pipeline(), WaitMode.DELAY, null),
                waiting(pipeline(), WaitMode.DELAY, 5), waiting(pipeline(), WaitMode.UNTIL_IDLE, 3600), pipeline())));
        verify(workflowRepository).create(any());
    }

    @Test
    void theMergeAndWaitFieldsAreStoredAndReadBack() {
        InternalWorkflowStageDTO merge = waiting(commit(CommitOperation.MERGE, null), WaitMode.UNTIL_IDLE, 45);
        merge.setMergeBase("master");

        workflowService.saveWorkflow("u1", new InternalWorkflowDTO("release", List.of(merge)));

        ArgumentCaptor<InternalWorkflowEntity> created = ArgumentCaptor.forClass(InternalWorkflowEntity.class);
        verify(workflowRepository).create(created.capture());
        InternalWorkflowStageEntity stage = created.getValue().getStages().getFirst();
        assertEquals("MERGE", stage.getCommitOperation());
        assertEquals("master", stage.getMergeBase());
        assertEquals("UNTIL_IDLE", stage.getWaitMode());
        assertEquals(45, stage.getWaitSeconds());

        when(workflowRepository.findByUser("u1")).thenReturn(List.of(created.getValue()));
        InternalWorkflowStageDTO read = workflowService.getWorkflows("u1").getFirst().getStages().getFirst();
        assertEquals(CommitOperation.MERGE, read.getCommitOperation());
        assertEquals("master", read.getMergeBase());
        assertEquals(WaitMode.UNTIL_IDLE, read.getWaitMode());
        assertEquals(45, read.getWaitSeconds());
    }

    @Test
    void theBranchTaskAndItsSourceBranchAreStoredAndReadBack() {
        workflowService.saveWorkflow("u1", new InternalWorkflowDTO("release", List.of(branch("release/1.4", "dev"))));

        ArgumentCaptor<InternalWorkflowEntity> created = ArgumentCaptor.forClass(InternalWorkflowEntity.class);
        verify(workflowRepository).create(created.capture());
        InternalWorkflowStageEntity stage = created.getValue().getStages().getFirst();
        assertEquals("BRANCH", stage.getTask());
        assertEquals("release/1.4", stage.getTargetBranch());
        assertEquals("dev", stage.getSourceBranch());

        when(workflowRepository.findByUser("u1")).thenReturn(List.of(created.getValue()));
        InternalWorkflowStageDTO read = workflowService.getWorkflows("u1").getFirst().getStages().getFirst();
        assertEquals(StageTask.BRANCH, read.getTask());
        assertEquals("dev", read.getSourceBranch());
    }

    @Test
    void aBranchStageCreatesTheBranchFromMainOrItsSourceBranch() throws InvalidWorkflowException {
        when(gitHubClient.createBranch(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(new CreateBranchAPI(201, null));

        InternalWorkflowActiveDTO run = runOne(branch(" release/1.4 ", null));
        runOne(branch("hotfix", " dev "));
        runOne(branch("hotfix", " "));

        assertEquals("succeeded", run.getStatus());
        assertEquals("succeeded", run.getStages().getFirst().getStatus());
        assertNull(run.getStages().getFirst().getNote());
        verify(gitHubClient).createBranch("polemonLX", "auth", "release/1.4", "main", "t1");
        verify(gitHubClient).createBranch("polemonLX", "auth", "hotfix", "dev", "t1");
        verify(gitHubClient).createBranch("polemonLX", "auth", "hotfix", "main", "t1");
    }

    @Test
    void aBranchThatAlreadyExistsIsASuccessAndOtherRefusalsFailTheStage() throws InvalidWorkflowException {
        when(gitHubClient.createBranch(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(
                new CreateBranchAPI(422, "Reference already exists"), new CreateBranchAPI(422, "a b is not a valid ref name"),
                new CreateBranchAPI(404, "Not Found"), new CreateBranchAPI(422, null));
        InternalWorkflowStageDTO release = branch("release", null);

        InternalWorkflowActiveDTO exists = runOne(release);
        assertEquals("succeeded", exists.getStatus());
        assertEquals("Branch release already exists, left as it is", exists.getStages().getFirst().getNote());

        assertEquals("Failed to create branch release from main on polemonLX/auth: a b is not a valid ref name", runOne(release).getError());
        assertEquals("Failed to create branch release from main on polemonLX/auth: Not Found", runOne(release).getError());
        InternalWorkflowActiveDTO noReason = runOne(release);
        assertEquals("failed", noReason.getStages().getFirst().getStatus());
        assertEquals("Failed to create branch release from main on polemonLX/auth: null", noReason.getError());
    }

    @Test
    void aBranchStageNeedsARepositoryAndABranchToCreate() throws InvalidWorkflowException {
        InternalWorkflowStageDTO noRepository = branch("release", null);
        noRepository.setRepository(null);

        assertEquals("Branch stage has no branch to create", runOne(branch(null, null)).getError());
        assertEquals("Branch stage has no branch to create", runOne(branch(" ", null)).getError());
        assertEquals("Branch stage has no repository", runOne(noRepository).getError());
        verify(gitHubClient, never()).createBranch(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aBranchStageWaitingUntilIdleWatchesTheBranchItStartsFrom() throws InvalidWorkflowException {
        when(gitHubClient.createBranch(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(new CreateBranchAPI(201, null));
        when(gitHubClient.getActiveRuns(anyString(), anyString(), anyString(), anyString())).thenReturn(List.of());
        List<String> notes = new ArrayList<>();
        onSleep = () -> notes.add(only("u1", "single").getStages().getFirst().getNote());

        InternalWorkflowActiveDTO run = runOne(waiting(branch("release/1.4", "dev"), WaitMode.UNTIL_IDLE, 30));

        assertEquals("succeeded", run.getStatus());
        assertEquals("Waiting 30 s before checking the runs on dev", notes.getFirst());
        verify(gitHubClient, times(2)).getActiveRuns("polemonLX", "auth", "dev", "t1");
        verify(gitHubClient, never()).getActiveRuns(anyString(), anyString(), eq("release/1.4"), anyString());
    }

    @Test
    void stageDetailsDescribeBranchStages() throws InvalidWorkflowException {
        storedFor("u1", "release");

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(
                branch("release/1.4", "dev"), waiting(branch(null, null), WaitMode.DELAY, 10))));

        List<InternalWorkflowStageActiveDTO> stages = only("u1").getStages();
        assertEquals(List.of("polemonLX/auth - Branch", "polemonLX/auth - Branch"), stages.stream().map(InternalWorkflowStageActiveDTO::getTitle).toList());
        assertEquals(List.of("create branch release/1.4 from dev", "create branch (no branch) from main · waits 10 s first"),
                stages.stream().map(InternalWorkflowStageActiveDTO::getDetails).toList());
    }

    @Test
    void aDelayWaitsBeforeTheStageStartsShowingItOnTheStage() throws InvalidWorkflowException {
        InternalWorkflowStageDTO commit = waiting(commit(CommitOperation.SET_FILE_CONTENT, "A"), WaitMode.DELAY, 45);
        List<String> seen = new ArrayList<>();
        onSleep = () -> seen.add(only("u1", "single").getStages().getFirst().getStatus() + ": "
                + only("u1", "single").getStages().getFirst().getNote());

        InternalWorkflowActiveDTO run = runOne(commit);

        assertEquals(List.of(Duration.ofSeconds(45)), sleeps);
        assertEquals(List.of("running: Waiting 45 s before starting"), seen);
        assertEquals("succeeded", run.getStatus());
        assertNull(run.getStages().getFirst().getNote());
        verify(gitHubClient).updateFileContent(anyString(), anyString(), eq("A"), any(), any(), anyString(), any(), anyString());
    }

    @Test
    void noWaitAndADelayWithoutSecondsUseTheirDefaults() throws InvalidWorkflowException {
        runOne(waiting(commit(CommitOperation.SET_FILE_CONTENT, "A"), WaitMode.NONE, 45));
        assertTrue(sleeps.isEmpty());

        runOne(waiting(commit(CommitOperation.SET_FILE_CONTENT, "A"), WaitMode.DELAY, null));
        assertEquals(List.of(Duration.ofSeconds(30)), sleeps);
    }

    @Test
    void untilIdleWaitsForTwoChecksInARowWithNoActiveRunOnTheBranch() throws InvalidWorkflowException {
        InternalWorkflowStageDTO pipeline = waiting(pipeline(), WaitMode.UNTIL_IDLE, null);
        pipeline.setTargetBranch("dev");
        when(gitHubClient.getActiveRuns("polemonLX", "auth", "dev", "t1"))
                .thenReturn(List.of(run(1, "in_progress", null)), null, List.of(), List.of(run(2, "queued", null)), List.of(), List.of());
        when(gitHubClient.findDispatchedRun(anyString(), anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(run(7, "completed", "success"));
        List<String> notes = new ArrayList<>();
        onSleep = () -> notes.add(only("u1", "single").getStages().getFirst().getNote());

        InternalWorkflowActiveDTO run = runOne(pipeline);

        assertEquals("succeeded", run.getStatus());
        assertEquals(Arrays.asList(
                "Waiting 30 s before checking the runs on dev",
                "Waiting for 1 run(s) on dev to finish",
                "Couldn't check the runs on dev, trying again",
                "No run active on dev, checking once more",
                "Waiting for 1 run(s) on dev to finish",
                "No run active on dev, checking once more",
                null), notes);
        assertEquals(Duration.ofSeconds(30), sleeps.getFirst());
        assertEquals(7, sleeps.size());
        verify(gitHubClient, times(6)).getActiveRuns("polemonLX", "auth", "dev", "t1");
        verify(gitHubClient).findDispatchedRun("polemonLX", "auth", "release.yml", "dev", START.plusSeconds(180).minusSeconds(10), "t1");
    }

    @Test
    void untilIdleChecksSlowlyWhenCallsRunLowUnlessItsOwnWaitIsLonger() throws InvalidWorkflowException {
        when(gitHubClient.getRateLimit("t1")).thenReturn(new RateLimitAPI(100, 5000, START));
        when(gitHubClient.getActiveRuns(anyString(), anyString(), anyString(), anyString())).thenReturn(List.of());

        runOne(waiting(commit(CommitOperation.SET_FILE_CONTENT, "A"), WaitMode.UNTIL_IDLE, 30));
        assertEquals(List.of(Duration.ofMinutes(2), Duration.ofMinutes(2)), sleeps);

        sleeps.clear();
        runOne(waiting(commit(CommitOperation.SET_FILE_CONTENT, "A"), WaitMode.UNTIL_IDLE, 300));
        assertEquals(List.of(Duration.ofSeconds(300), Duration.ofSeconds(300)), sleeps);
        verify(gitHubClient, times(4)).getActiveRuns("polemonLX", "auth", "main", "t1");
    }

    @Test
    void untilIdleFailsTheStageAfterTheWaitTimeout() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO first = waiting(pipeline(), WaitMode.UNTIL_IDLE, 60);
        InternalWorkflowStageDTO after = commit(CommitOperation.SET_FILE_CONTENT, "NEXT");
        after.setRunMode(RunMode.AFTER_PREVIOUS_FINISHES);
        when(gitHubClient.getActiveRuns(anyString(), anyString(), anyString(), anyString())).thenReturn(List.of(run(1, "queued", null)));

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(first, after)));
        runQueued();

        assertEquals(60, sleeps.size());
        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("failed", run.getStatus());
        assertEquals("Runs still active on main of polemonLX/auth after 60 min", run.getError());
        assertEquals(List.of("failed", "cancelled"), run.getStages().stream().map(InternalWorkflowStageActiveDTO::getStatus).toList());
        assertNull(run.getStages().getFirst().getNote());
        verify(gitHubClient, never()).dispatchWorkflow(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void stoppingWhileWaitingStopsTheRunBeforeTheStageStarts() throws InvalidWorkflowException {
        onSleep = () -> workflowService.stopWorkflow("u1", "single");

        InternalWorkflowActiveDTO run = runOne(waiting(pipeline(), WaitMode.UNTIL_IDLE, 30));

        assertEquals("stopped", run.getStatus());
        assertEquals("stopped", run.getStages().getFirst().getStatus());
        assertNull(run.getStages().getFirst().getNote());
        verify(gitHubClient, never()).getActiveRuns(anyString(), anyString(), anyString(), anyString());
        verify(gitHubClient, never()).dispatchWorkflow(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void theWaitsOfAGroupRunSideBySide() throws InvalidWorkflowException {
        storedFor("u1", "release");
        List<InternalWorkflowStageDTO> stages = new ArrayList<>();
        for (String repository : List.of("kafka", "http", "diameter")) {
            InternalWorkflowStageDTO stage = waiting(pipeline(), WaitMode.UNTIL_IDLE, 20);
            stage.setRepository(new RepositoryDTO("polemonLX", repository));
            stage.setRunMode(RunMode.WITH_PREVIOUS);
            stages.add(stage);
        }
        when(gitHubClient.findDispatchedRun(anyString(), anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(run(7, "completed", "success"));

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", stages));
        runQueued();

        assertEquals(List.of(Duration.ofSeconds(20), Duration.ofSeconds(20), Duration.ofSeconds(10)), sleeps);
        for (String repository : List.of("kafka", "http", "diameter")) {
            verify(gitHubClient, times(2)).getActiveRuns("polemonLX", repository, "main", "t1");
            verify(gitHubClient).findDispatchedRun("polemonLX", repository, "release.yml", "main", START.plusSeconds(40).minusSeconds(10), "t1");
        }
        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("succeeded", run.getStatus());
        assertEquals(List.of("succeeded", "succeeded", "succeeded"), run.getStages().stream().map(InternalWorkflowStageActiveDTO::getStatus).toList());
    }

    @Test
    void aStageOfAGroupStartsAsSoonAsItsOwnWaitIsOver() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO longDelay = waiting(commit(CommitOperation.SET_FILE_CONTENT, "A"), WaitMode.DELAY, 45);
        InternalWorkflowStageDTO shortDelay = waiting(commit(CommitOperation.SET_FILE_CONTENT, "B"), WaitMode.DELAY, 10);
        shortDelay.setRunMode(RunMode.WITH_PREVIOUS);
        InternalWorkflowStageDTO noWait = commit(CommitOperation.SET_FILE_CONTENT, "C");
        noWait.setRunMode(RunMode.WITH_PREVIOUS);

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(longDelay, shortDelay, noWait)));
        runQueued();

        InOrder order = inOrder(gitHubClient);
        order.verify(gitHubClient).updateFileContent(anyString(), anyString(), eq("C"), any(), any(), anyString(), any(), anyString());
        order.verify(gitHubClient).updateFileContent(anyString(), anyString(), eq("B"), any(), any(), anyString(), any(), anyString());
        order.verify(gitHubClient).updateFileContent(anyString(), anyString(), eq("A"), any(), any(), anyString(), any(), anyString());
        assertEquals(List.of(Duration.ofSeconds(10), Duration.ofSeconds(35)), sleeps);
        assertEquals("succeeded", only("u1").getStatus());
    }

    @Test
    void aWaitThatFailsLetsTheOtherWaitsOfItsGroupGoOn() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO neverIdle = waiting(pipeline(), WaitMode.UNTIL_IDLE, 60);
        InternalWorkflowStageDTO soon = waiting(commit(CommitOperation.SET_FILE_CONTENT, "B"), WaitMode.DELAY, 30);
        soon.setRunMode(RunMode.WITH_PREVIOUS);
        InternalWorkflowStageDTO late = waiting(commit(CommitOperation.SET_FILE_CONTENT, "C"), WaitMode.DELAY, 3600);
        late.setRunMode(RunMode.WITH_PREVIOUS);
        when(gitHubClient.getActiveRuns(anyString(), anyString(), anyString(), anyString())).thenReturn(List.of(run(1, "queued", null)));

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(neverIdle, soon, late)));
        runQueued();

        verify(gitHubClient).updateFileContent(anyString(), anyString(), eq("B"), any(), any(), anyString(), any(), anyString());
        verify(gitHubClient).updateFileContent(anyString(), anyString(), eq("C"), any(), any(), anyString(), any(), anyString());
        verify(gitHubClient, never()).dispatchWorkflow(anyString(), anyString(), anyString(), anyString(), anyString());
        InternalWorkflowActiveDTO run = only("u1");
        assertEquals("failed", run.getStatus());
        assertEquals("Runs still active on main of polemonLX/auth after 60 min", run.getError());
        assertEquals(List.of("failed", "succeeded", "succeeded"), run.getStages().stream().map(InternalWorkflowStageActiveDTO::getStatus).toList());
        assertTrue(run.getStages().stream().allMatch(stage -> stage.getNote() == null));
    }

    @Test
    void aWaitThatCantBeginFailsItsStage() throws InvalidWorkflowException {
        when(gitHubClient.getRateLimit("t1")).thenThrow(new IllegalStateException("rate limit unreadable"));

        InternalWorkflowActiveDTO run = runOne(waiting(pipeline(), WaitMode.UNTIL_IDLE, 30));

        assertEquals("failed", run.getStatus());
        assertEquals("rate limit unreadable", run.getError());
        assertEquals("failed", run.getStages().getFirst().getStatus());
        assertNull(run.getStages().getFirst().getNote());
        verify(gitHubClient, never()).getActiveRuns(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aMergeMergesTheBranchIntoMainWithADefaultMessage() throws InvalidWorkflowException {
        when(gitHubClient.merge(anyString(), anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(new MergeAPI(201, null));
        InternalWorkflowStageDTO merge = commit(CommitOperation.MERGE, null);
        merge.setTargetBranch("release");

        InternalWorkflowActiveDTO run = runOne(merge);

        assertEquals("succeeded", run.getStatus());
        assertNull(run.getStages().getFirst().getNote());
        verify(gitHubClient).merge("polemonLX", "auth", "main", "release", "Merge release into main", "t1");
        verify(gitHubClient, never()).getFileContent(anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test
    void aMergeTakesItsBaseAndMessageAndNothingToMergeIsASuccess() throws InvalidWorkflowException {
        when(gitHubClient.merge(anyString(), anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(new MergeAPI(204, null));
        InternalWorkflowStageDTO merge = commit(CommitOperation.MERGE, null);
        merge.setTargetBranch("release");
        merge.setMergeBase(" master ");
        merge.setCommitMessage("Release 1.4.0");

        InternalWorkflowActiveDTO run = runOne(merge);

        assertEquals("succeeded", run.getStatus());
        assertEquals("Nothing to merge: master already has release", run.getStages().getFirst().getNote());
        verify(gitHubClient).merge("polemonLX", "auth", "master", "release", "Release 1.4.0", "t1");
    }

    @Test
    void aMergeGitHubRefusesFailsTheStageWithTheReason() throws InvalidWorkflowException {
        InternalWorkflowStageDTO merge = commit(CommitOperation.MERGE, null);
        merge.setTargetBranch("release");
        merge.setCommitMessage(" ");
        when(gitHubClient.merge(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new MergeAPI(409, "Merge conflict"), new MergeAPI(422, "Protected branch"), new MergeAPI(0, "No GitHub token"));

        assertEquals("Merge conflict: release into main on polemonLX/auth", runOne(merge).getError());
        assertEquals("Failed to merge release into main on polemonLX/auth: Protected branch", runOne(merge).getError());
        assertEquals("Failed to merge release into main on polemonLX/auth: No GitHub token", runOne(merge).getError());
    }

    @Test
    void aMergeNeedsABranchToMerge() throws InvalidWorkflowException {
        InternalWorkflowStageDTO blank = commit(CommitOperation.MERGE, null);
        blank.setTargetBranch(" ");

        assertEquals("Merge stage has no branch to merge", runOne(commit(CommitOperation.MERGE, null)).getError());
        assertEquals("Merge stage has no branch to merge", runOne(blank).getError());
        verify(gitHubClient, never()).merge(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void stageDetailsDescribeMergesAndWaits() throws InvalidWorkflowException {
        storedFor("u1", "release");
        InternalWorkflowStageDTO merge = commit(CommitOperation.MERGE, null);
        merge.setTargetBranch("release");
        merge.setMergeBase("master");
        InternalWorkflowStageDTO unchosen = commit(CommitOperation.MERGE, null);
        InternalWorkflowStageDTO delay = waiting(pipeline(), WaitMode.DELAY, null);
        delay.setTargetBranch("dev");
        InternalWorkflowStageDTO idle = waiting(commit(CommitOperation.SET_FILE_CONTENT, "VERSION"), WaitMode.UNTIL_IDLE, 45);
        InternalWorkflowStageDTO none = waiting(pipeline(), WaitMode.NONE, 45);
        InternalWorkflowStageDTO onlyWait = waiting(new InternalWorkflowStageDTO(), WaitMode.DELAY, 10);
        onlyWait.setCommitOperation(CommitOperation.MERGE);
        onlyWait.setTargetBranch("dev");

        workflowService.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(merge, unchosen, delay, idle, none, onlyWait)));

        assertEquals(List.of("merge release into master", "merge (no branch) into main", "pipeline: " + URL + " on dev · waits 30 s first",
                        "set content of VERSION · waits until no runs on the branch (checks every 45 s)", "pipeline: " + URL, "on dev · waits 10 s first"),
                only("u1").getStages().stream().map(InternalWorkflowStageActiveDTO::getDetails).toList());
    }

    @Test
    void theServiceRunsWorkflowsOnTheirOwnThreads() throws Exception {
        WorkflowService service = new WorkflowService(workflowRepository, gitHubClient, authService,
                Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(2), 500, Duration.ofMinutes(5), Duration.ofHours(1));
        storedFor("u1", "release");

        service.startWorkflow("u1", new InternalWorkflowDTO("release", List.of(commit(CommitOperation.SET_FILE_CONTENT, "A"))));

        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (service.getInternalWorkflowActiveList("u1").getFirst().isActive() && System.nanoTime() < deadline)
            Thread.sleep(10);
        assertEquals("succeeded", service.getInternalWorkflowActiveList("u1").getFirst().getStatus());
    }

    private void sleep(Duration duration) throws InterruptedException {
        sleeps.add(duration);
        clock.now = clock.now.plus(duration);
        onSleep.run();
        if (Thread.interrupted())
            throw new InterruptedException();
    }

    private void runQueued() {
        List<Runnable> tasks = new ArrayList<>(queued);
        queued.clear();
        tasks.forEach(Runnable::run);
    }

    private InternalWorkflowActiveDTO runOne(InternalWorkflowStageDTO stage) throws InvalidWorkflowException {
        storedFor("u1", "single");
        workflowService.dismissWorkflow("u1", "single");
        workflowService.startWorkflow("u1", new InternalWorkflowDTO("single", List.of(stage)));
        runQueued();
        return only("u1", "single");
    }

    private InternalWorkflowActiveDTO only(String userId) {
        List<InternalWorkflowActiveDTO> runs = workflowService.getInternalWorkflowActiveList(userId);
        assertEquals(1, runs.size());
        return runs.getFirst();
    }

    private InternalWorkflowActiveDTO only(String userId, String name) {
        return workflowService.getInternalWorkflowActiveList(userId).stream()
                .filter(run -> run.getWorkflowName().equals(name))
                .findFirst().orElseThrow();
    }

    private void storedFor(String userId, String... names) {
        List<InternalWorkflowEntity> workflows = new ArrayList<>();
        for (String name : names)
            workflows.add(stored("w-" + name, name));
        when(workflowRepository.findByUser(userId)).thenReturn(workflows);
    }

    private static WorkflowRunAPI run(long id, String status, String conclusion) {
        return new WorkflowRunAPI(id, 1, "Release", status, conclusion, "main", "workflow_dispatch",
                "https://github.com/polemonLX/auth/actions/runs/" + id, START);
    }

    private static InternalWorkflowDTO workflow(String name) {
        return new InternalWorkflowDTO(name, List.of(pipeline()));
    }

    private static InternalWorkflowStageDTO pipeline() {
        InternalWorkflowStageDTO stage = new InternalWorkflowStageDTO();
        stage.setRepository(new RepositoryDTO("polemonLX", "auth"));
        stage.setTask(StageTask.WORKFLOW);
        stage.setWorkflowUrl(URL);
        return stage;
    }

    private static InternalWorkflowStageDTO commit(CommitOperation operation, String file) {
        InternalWorkflowStageDTO stage = new InternalWorkflowStageDTO();
        stage.setRepository(new RepositoryDTO("polemonLX", "auth"));
        stage.setTask(StageTask.COMMIT);
        stage.setCommitOperation(operation);
        stage.setCommitFilePath(file);
        return stage;
    }

    private static InternalWorkflowStageDTO branch(String target, String source) {
        InternalWorkflowStageDTO stage = new InternalWorkflowStageDTO();
        stage.setRepository(new RepositoryDTO("polemonLX", "auth"));
        stage.setTask(StageTask.BRANCH);
        stage.setTargetBranch(target);
        stage.setSourceBranch(source);
        return stage;
    }

    private static InternalWorkflowStageDTO waiting(InternalWorkflowStageDTO stage, WaitMode mode, Integer seconds) {
        stage.setWaitMode(mode);
        stage.setWaitSeconds(seconds);
        return stage;
    }

    private static InternalWorkflowEntity stored(String id, String name) {
        InternalWorkflowStageEntity stage = new InternalWorkflowStageEntity();
        stage.setRepository(new InternalWorkflowStageEntity.RepositoryRef("polemonLX", "auth"));
        stage.setTask("WORKFLOW");
        InternalWorkflowEntity workflow = new InternalWorkflowEntity(name, List.of(stage));
        workflow.setId(id);
        workflow.setUserId("u1");
        return workflow;
    }

    private static final class MovingClock extends Clock {

        private Instant now = START;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

    }

}
