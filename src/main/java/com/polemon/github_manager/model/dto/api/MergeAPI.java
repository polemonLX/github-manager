package com.polemon.github_manager.model.dto.api;

/**
 * GitHub's answer to merging one branch into another. Live data from the
 * GitHub API; never persisted.
 *
 * @param status  The HTTP status GitHub answered: {@code 201} merged, {@code 204} nothing to merge,
 *                {@code 409} a conflict, anything else refused; {@code 0} when GitHub didn't answer.
 * @param message GitHub's reason when the merge didn't happen; {@code null} otherwise.
 */
public record MergeAPI(int status, String message) {

}
