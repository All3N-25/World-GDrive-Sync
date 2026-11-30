# Working in a git worktree

An isolated agent's shell commands are refused when it can't be verified that they stay inside the worktree. Keep commands simple enough to verify:

- **Git:** one plain `git` command per Bash call, with nothing chained or piped to it.
- **Builds:** run `./gradlew` in its own call.
- **File changes:** use the Edit and Write tools.

The repo path contains a space, so quote it wherever it appears.
