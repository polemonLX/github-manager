package com.polemon.github_manager.controller.web;

import com.polemon.github_manager.exceptions.InvalidWorkflowException;
import com.polemon.github_manager.model.dto.InternalWorkflowDTO;
import com.polemon.github_manager.model.dto.InternalWorkflowStageDTO;
import com.polemon.github_manager.model.dto.RepositoryDTO;
import com.polemon.github_manager.service.RepositoryService;
import com.polemon.github_manager.service.WorkflowService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

class WorkflowsControllerTest {

    private static final String BODY = "{\"name\":\"release\",\"stages\":[{\"task\":\"COMMIT\"}]}";

    private final RepositoryService repositoryService = mock(RepositoryService.class);
    private final WorkflowService workflowService = mock(WorkflowService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new WorkflowsController(repositoryService, workflowService))
            .setCustomArgumentResolvers(new FixedIdentity())
            .build();

    @Test
    void saveStoresTheWorkflowForTheCallerAndRendersTheFragment() throws Exception {
        mvc.perform(post("/workflows/save").header("HX-Request", "true").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(view().name("pages/workflows :: content"));

        verify(workflowService).saveWorkflow(eq("u1"), any(InternalWorkflowDTO.class));
    }

    @Test
    void anInvalidWorkflowIsA400WithTheReason() throws Exception {
        doThrow(new IllegalArgumentException("A workflow named 'release' already exists"))
                .when(workflowService).saveWorkflow(eq("u1"), any(InternalWorkflowDTO.class));

        mvc.perform(post("/workflows/save").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error").value("A workflow named 'release' already exists"));
    }

    @Test
    void exportDownloadsTheCallersWorkflowAsIndentedJsonWithoutUnsetFields() throws Exception {
        InternalWorkflowStageDTO stage = new InternalWorkflowStageDTO();
        stage.setRepository(new RepositoryDTO("polemonLX", "auth"));
        stage.setTask(InternalWorkflowStageDTO.StageTask.BRANCH);
        stage.setTargetBranch("release/6.7");
        InternalWorkflowDTO stored = new InternalWorkflowDTO("release 6.7", List.of(stage));
        stored.setOriginalName("old");
        when(workflowService.getWorkflows("u1")).thenReturn(List.of(new InternalWorkflowDTO("other", List.of()), stored));

        String json = mvc.perform(get("/workflows/export").param("workflowName", "release 6.7"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(header().string("Content-Disposition", containsString("filename*=UTF-8''release%206.7.json")))
                .andExpect(jsonPath("$.name").value("release 6.7"))
                .andExpect(jsonPath("$.stages[0].repository.owner").value("polemonLX"))
                .andExpect(jsonPath("$.stages[0].repository.name").value("auth"))
                .andExpect(jsonPath("$.stages[0].task").value("BRANCH"))
                .andExpect(jsonPath("$.stages[0].targetBranch").value("release/6.7"))
                .andExpect(jsonPath("$.originalName").doesNotExist())
                .andExpect(jsonPath("$.stages[0].commitOperation").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        assertTrue(json.contains("\n  \"stages\""));
    }

    @Test
    void exportingAWorkflowTheCallerDoesntHaveIsA404() throws Exception {
        when(workflowService.getWorkflows("u1")).thenReturn(List.of(new InternalWorkflowDTO("release", List.of())));

        mvc.perform(get("/workflows/export").param("workflowName", "deploy"))
                .andExpect(status().isNotFound());
    }

    @Test
    void thePageHasWhatTheBuilderNeeds() throws Exception {
        List<RepositoryDTO> repositories = List.of(new RepositoryDTO("polemonLX", "auth"));
        List<InternalWorkflowDTO> workflows = List.of(new InternalWorkflowDTO("release", List.of()));
        when(repositoryService.getRepositories("u1")).thenReturn(repositories);
        when(workflowService.getWorkflows("u1")).thenReturn(workflows);
        when(workflowService.getStagesToRetry("u1")).thenReturn(Map.of("release", List.of(2)));

        mvc.perform(get("/workflows"))
                .andExpect(status().isOk())
                .andExpect(view().name("layouts/main"))
                .andExpect(model().attribute("content", "pages/workflows :: content"))
                .andExpect(model().attribute("repositories", repositories))
                .andExpect(model().attribute("workflows", workflows))
                .andExpect(model().attribute("stagesToRetry", Map.of("release", List.of(2))))
                .andExpect(model().attribute("stageTasks", InternalWorkflowStageDTO.StageTask.values()))
                .andExpect(model().attribute("commitOperations", InternalWorkflowStageDTO.CommitOperation.values()))
                .andExpect(model().attribute("runModes", InternalWorkflowStageDTO.RunMode.values()))
                .andExpect(model().attribute("versionParts", InternalWorkflowStageDTO.VersionPart.values()))
                .andExpect(model().attribute("waitModes", InternalWorkflowStageDTO.WaitMode.values()));

        mvc.perform(get("/workflows").header("HX-Request", "true"))
                .andExpect(view().name("pages/workflows :: content"));
    }

    @Test
    void updatesAndDeletesTheCallersWorkflows() throws Exception {
        mvc.perform(patch("/workflows/update").header("HX-Request", "true").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(view().name("pages/workflows :: content"));
        mvc.perform(delete("/workflows/delete/release").header("HX-Request", "true"))
                .andExpect(view().name("pages/workflows :: content"));

        verify(workflowService).updateWorkflow(eq("u1"), any(InternalWorkflowDTO.class));
        verify(workflowService).deleteWorkflow("u1", "release");
    }

    @Test
    void anUpdateCarriesTheOriginalNameAndARefusedRenameIsA400() throws Exception {
        String rename = "{\"name\":\"release-2\",\"originalName\":\"release\",\"stages\":[{\"task\":\"COMMIT\"}]}";
        ArgumentCaptor<InternalWorkflowDTO> updated = ArgumentCaptor.forClass(InternalWorkflowDTO.class);

        mvc.perform(patch("/workflows/update").header("HX-Request", "true").contentType(MediaType.APPLICATION_JSON).content(rename))
                .andExpect(view().name("pages/workflows :: content"));
        verify(workflowService).updateWorkflow(eq("u1"), updated.capture());
        assertEquals("release-2", updated.getValue().getName());
        assertEquals("release", updated.getValue().getOriginalName());

        doThrow(new IllegalArgumentException("A workflow named 'deploy' already exists"))
                .when(workflowService).updateWorkflow(eq("u1"), any(InternalWorkflowDTO.class));
        mvc.perform(patch("/workflows/update").contentType(MediaType.APPLICATION_JSON).content(rename))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("A workflow named 'deploy' already exists"));
    }

    @Test
    void startsAndStopsAWorkflow() throws Exception {
        mvc.perform(post("/workflows/start").header("HX-Request", "true").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(view().name("pages/workflows :: content"));
        mvc.perform(post("/workflows/stop").param("workflowName", "release").header("HX-Request", "true"))
                .andExpect(view().name("pages/workflows :: content"));

        verify(workflowService).startWorkflow(eq("u1"), any(InternalWorkflowDTO.class));
        verify(workflowService).stopWorkflow("u1", "release");
    }

    @Test
    void aWorkflowThatCantStartIsA400WithTheReason() throws Exception {
        doThrow(new InvalidWorkflowException("Workflow 'release' is already running"))
                .when(workflowService).startWorkflow(eq("u1"), any(InternalWorkflowDTO.class));

        mvc.perform(post("/workflows/start").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isBadRequest())
                .andExpect(view().name("pages/workflows :: startWorkflowError"))
                .andExpect(model().attribute("error", "Workflow 'release' is already running"));
    }

}
