package com.polemon.github_manager.model.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.*;

import java.util.LinkedList;
import java.util.List;

/**
 * A user-defined workflow: a named, ordered sequence of {@link InternalWorkflowStageDTO}
 * stages persisted to the configuration file. The name serves as the workflow's
 * identity for update and delete operations. It is also the JSON a workflow is
 * exported as and imported from; unset fields are left out of it.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@ToString
@JsonInclude(JsonInclude.Include.NON_NULL)
public class InternalWorkflowDTO {

    /**
     * The workflow's name, used as its identifier.
     */
    private String name;

    /**
     * The ordered stages that make up the workflow.
     */
    private List<InternalWorkflowStageDTO> stages = new LinkedList<>();

    /**
     * On an update, the name the workflow had before it, when the update renames it;
     * {@code null} otherwise.
     */
    private String originalName;

    public InternalWorkflowDTO(String name, List<InternalWorkflowStageDTO> stages) {
        this.name = name;
        this.stages = stages;
    }

}
