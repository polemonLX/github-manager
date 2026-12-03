package com.polemon.github_manager.model.dto.api;

/**
 * GitHub's answer to creating a branch from another one. Live data from the
 * GitHub API; never persisted.
 *
 * @param status  The HTTP status GitHub answered: {@code 201} created, {@code 422} refused (among
 *                others, a branch that already exists), {@code 404} the branch to start from or the
 *                repository not found; {@code 0} when GitHub didn't answer.
 * @param message GitHub's reason when the branch wasn't created; {@code null} otherwise.
 */
public record CreateBranchAPI(int status, String message) {

}
