# How to contribute to Terrakube
First, thanks for taking the time to contribute to our project! There are many ways you can help out.

### Questions

If you have a question that needs an answer, [create an issue](https://github.com/terrakube-io/terrakube/issues/new), and label it as a question.

### Issues for bugs or feature requests

If you encounter any bugs in the code, or want to request a new feature or enhancement, please [create an issue](https://github.com/terrakube-io/terrakube/issues/new) to report it. Kindly add a label to indicate what type of issue it is.

### Contribute Code

We welcome pull requests for bug fixes. For a new feature or a material change,
please create an issue first so we can discuss the approach.

If you want to understand where services, packages, and the run execution path live, start with the [Repository code map](docs/contributing/code-map.md). Architecture rules and subsystem best practices for contributors (and AI coding assistants) are documented in [AGENTS.md](AGENTS.md) and [`.agents/skills/`](.agents/skills/).

If you want to develop or test Terrakube locally, please read the
[development guide](.devcontainer/README.md). It covers macOS, Linux, Windows,
and WSL using Dev Containers.

For a browser-hosted development environment, see the
[GitHub Codespaces guide](development.md).

### Test before opening a pull request

Please test your change locally before opening a pull request. Run the checks
that apply to the files you changed:

```sh
# Backend or shared changes (-T 1C builds registry and executor while api runs its tests)
mvn -B -T 1C verify -Dspring-boot.build-image.skip=true

# UI changes
cd ui
yarn install --immutable
yarn check   # lint, format, typecheck and unit tests
yarn build
```

For a behavior change, use the local Dev Container to verify the affected flow.
In the pull request, briefly say what you ran and checked. If something cannot
be tested locally, say why so reviewers can help.

A sentence is enough. For example, “I switched from workspace A to B while
A's run was pending. Only B's runs appeared after the switch.”

If you're blocked, be specific. For example, “I ran `yarn check` successfully.
I couldn't check the workspace switch locally because Docker wouldn't start.”
CodeRabbit may ask for missing details on behavior changes. This is advisory.

### Create a pull request

- Keep each pull request focused and describe both the problem and the change.
- Link the related issue when one exists.
- Add or update tests and documentation when the change needs them.
- Include screenshots or recordings for user-interface changes.
- Follow the project's [commit-message best practices](https://github.com/trein/dev-best-practices/wiki/Git-Commit-Best-Practices).

### CodeRabbit reviews

CodeRabbit automatically reviews pull requests to `main` when they're ready
for review. Drafts skip automatic review. On maintenance branches such as
`release/2.34.X`, automatic review depends on which configuration CodeRabbit
loads for the pull request. Coverage can vary, especially for forks.

**Keep security concerns private.** CodeRabbit comments and replies are public.
If you suspect a vulnerability, including one in existing code, follow
[SECURITY.md](SECURITY.md) to report it privately. If a bot posts sensitive
details, alert maintainers privately with a link. Avoid quoting the finding
or asking the bot to elaborate. Do not assume it filed a report.

Maintainers make the final decision. For other feedback, feel free to explain
in the thread why a suggestion doesn't fit your change. Mention
`@coderabbitai` if you want the bot to reply.

To control reviews, post one of these commands as a pull request comment.

- `@coderabbitai pause` pauses automatic reviews while you make changes.
- `@coderabbitai resume` turns automatic reviews back on.
- `@coderabbitai review` reviews changes since the last review.
- `@coderabbitai full review` reviews the entire pull request again.

See the [Terrakube review settings](.coderabbit.yaml) and
[CodeRabbit command reference](https://docs.coderabbit.ai/reference/review-commands).

### Pull request labels

Labels are applied automatically to help maintainers triage; you do not need to set them.

- `terrakube-*` and `area/*` describe the code the pull request touches.
- `author/*` shows whether this is a first contribution. It never changes how thorough the review is.
- `size/*` is the number of lines changed. Pull requests labelled `size/XL` are easier to review when split.
- `type/*` comes from a conventional-commit title such as `fix(api): ...` or `feat(ui): ...`. A `!` after the type marks a breaking change.
- `needs-tests` and `needs-description` mean the change has no test changes or the Testing section is empty.

By participating, you agree to follow the [Code of Conduct](CODE_OF_CONDUCT.md).
