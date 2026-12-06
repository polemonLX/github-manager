package com.polemon.github_manager.controller.web;

import com.polemon.github_manager.model.dto.InternalWorkflowDTO;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO.CommitOperation;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO.StageTask;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO.WaitMode;
import com.polemon.github_manager.model.dto.RepositoryDTO;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Renders the workflows page, so template mistakes show up in the build
 * instead of at runtime.
 */
class WorkflowsPageTest {

    @Test
    void theBuilderOffersTheMergeOperationAndTheWait() {
        String html = squash(render(List.of()));

        assertTrue(html.contains("<option value=\"MERGE\">Merge into another branch</option>"));
        assertTrue(html.contains("id=\"wfMergeBase\""));
        assertTrue(html.contains("id=\"wfWaitField\""));
        assertTrue(html.contains("<button type=\"button\" class=\"wf-runmode-btn active\" data-value=\"NONE\">No wait</button>"));
        assertTrue(html.contains("data-value=\"UNTIL_IDLE\">Until no runs on the branch</button>"));
        assertTrue(html.contains("id=\"wfWaitSeconds\" min=\"5\" max=\"3600\" value=\"30\""));
        assertTrue(html.contains("No workflows created yet."));
    }

    @Test
    void cardsDescribeMergesAndWaitsAndCarryThemToTheBuilder() {
        InternalWorkflowStageDTO merge = stage(StageTask.COMMIT, CommitOperation.MERGE);
        merge.setTargetBranch("release");
        merge.setMergeBase("master");
        merge.setWaitMode(WaitMode.UNTIL_IDLE);
        merge.setWaitSeconds(45);
        InternalWorkflowStageDTO unchosen = stage(StageTask.COMMIT, CommitOperation.MERGE);
        InternalWorkflowStageDTO pipeline = stage(StageTask.WORKFLOW, null);
        pipeline.setWorkflowUrl("release.yml");
        pipeline.setTargetBranch("dev");
        pipeline.setWaitMode(WaitMode.DELAY);
        InternalWorkflowStageDTO none = stage(StageTask.WORKFLOW, null);
        none.setWorkflowUrl("ci.yml");
        none.setWaitMode(WaitMode.NONE);

        String html = squash(render(List.of(new InternalWorkflowDTO("release", List.of(merge, unchosen, pipeline, none)))));

        assertTrue(html.contains("data-merge-base=\"master\" data-wait-mode=\"UNTIL_IDLE\" data-wait-seconds=\"45\""));
        assertTrue(html.contains("<span>merge release into master</span>"));
        assertTrue(html.contains("<span> · waits until no runs on the branch (checks every 45 s)</span>"));
        assertTrue(html.contains("<span>merge the branch chosen at start into main</span>"));
        assertFalse(html.contains("<span> on release</span>"));
        assertTrue(html.contains("<span>pipeline: release.yml</span> <span> on dev</span> <span> · waits 30 s first</span>"));
        assertTrue(html.contains("<span>pipeline: ci.yml</span> </div>"));
    }

    @Test
    void theBuilderOffersTheBranchTaskAndCardsDescribeIt() {
        InternalWorkflowStageDTO branch = stage(StageTask.BRANCH, null);
        branch.setTargetBranch("release/1.4");
        branch.setSourceBranch("dev");
        InternalWorkflowStageDTO unchosen = stage(StageTask.BRANCH, null);

        String html = squash(render(List.of(new InternalWorkflowDTO("release", List.of(branch, unchosen)))));

        assertTrue(html.contains("<option value=\"BRANCH\">Branch</option>"));
        assertTrue(html.contains("id=\"wfNewBranchFields\""));
        assertTrue(html.contains("id=\"wfSourceBranch\""));
        assertTrue(html.contains("data-source-branch=\"dev\""));
        assertTrue(html.contains("polemonLX/auth — Branch"));
        assertTrue(html.contains("<span>create branch release/1.4 from dev</span>"));
        assertTrue(html.contains("<span>create branch chosen at start from main</span>"));
        assertFalse(html.contains("<span> on release/1.4</span>"));
    }

    @Test
    void cardsCanBeExportedAndTheBuilderCanImport() {
        String html = squash(render(List.of(new InternalWorkflowDTO("release 6.7", List.of(stage(StageTask.BRANCH, null))))));

        assertTrue(html.contains("<button type=\"button\" class=\"btn workflow-export-btn\" data-workflow-name=\"release 6.7\">Export</button>"));
        assertTrue(html.contains("id=\"wfImportBtn\""));
        assertTrue(html.contains("id=\"importWorkflowModal\""));
        assertTrue(html.contains("id=\"importWorkflowFile\" accept=\".json,application/json\""));
        assertTrue(html.contains("id=\"importWorkflowText\""));
        assertTrue(html.contains("id=\"importWorkflowConfirmBtn\">Load into builder</button>"));
    }

    @Test
    void theStartDialogPicksFiltersAndSetsValuesOnManyStages() {
        String html = squash(render(List.of()));

        assertTrue(html.contains("class=\"modal-content wf-start-dialog\""));
        assertTrue(html.contains("id=\"wfStartSelectAll\">All</button>"));
        assertTrue(html.contains("id=\"wfStartSelectNone\">None</button>"));
        assertTrue(html.contains("id=\"wfStartSelectRetry\""));
        assertTrue(html.contains("id=\"wfStartFilter\""));
        assertTrue(html.contains("<option value=\"branch\">Branch</option>"));
        assertTrue(html.contains("<option value=\"wait\">Wait before starting</option>"));
        assertTrue(html.contains("<div class=\"wf-runmode\" id=\"wfBulkWaitMode\"> <button type=\"button\" class=\"wf-runmode-btn active\" data-value=\"NONE\">No wait</button>"));
        assertTrue(html.contains("id=\"wfBulkApply\">Apply</button>"));
    }

    @Test
    void theStartButtonCarriesTheStagesTheLastRunDidntFinish() {
        List<InternalWorkflowDTO> workflows = List.of(new InternalWorkflowDTO("release", List.of(stage(StageTask.BRANCH, null))),
                new InternalWorkflowDTO("deploy", List.of(stage(StageTask.BRANCH, null))));

        String html = squash(render(workflows, Map.of("release", List.of(0, 3, 4))));

        assertTrue(html.contains("data-workflow-name=\"release\" data-retry=\"0,3,4\">Start</button>"));
        assertTrue(html.contains("data-workflow-name=\"deploy\">Start</button>"));
    }

    private static InternalWorkflowStageDTO stage(StageTask task, CommitOperation operation) {
        InternalWorkflowStageDTO stage = new InternalWorkflowStageDTO();
        stage.setRepository(new RepositoryDTO("polemonLX", "auth"));
        stage.setTask(task);
        stage.setCommitOperation(operation);
        return stage;
    }

    private static String squash(String html) {
        return html.replaceAll("\\s+", " ");
    }

    private static String render(List<InternalWorkflowDTO> workflows) {
        return render(workflows, Map.of());
    }

    private static String render(List<InternalWorkflowDTO> workflows, Map<String, List<Integer>> stagesToRetry) {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);

        Map<String, Object> model = new HashMap<>();
        model.put("repositories", List.of(new RepositoryDTO("polemonLX", "auth")));
        model.put("workflows", workflows);
        model.put("stagesToRetry", stagesToRetry);
        model.put("stageTasks", StageTask.values());
        model.put("commitOperations", CommitOperation.values());
        model.put("runModes", InternalWorkflowStageDTO.RunMode.values());
        model.put("versionParts", InternalWorkflowStageDTO.VersionPart.values());
        model.put("waitModes", WaitMode.values());

        MockServletContext servletContext = new MockServletContext();
        MockHttpServletRequest request = new MockHttpServletRequest(servletContext);
        request.setRequestURI("/workflows");
        WebContext context = new WebContext(JakartaServletWebApplication.buildApplication(servletContext)
                .buildExchange(request, new MockHttpServletResponse()), Locale.US, model);
        return engine.process("pages/workflows", Set.of("content"), context);
    }

}
