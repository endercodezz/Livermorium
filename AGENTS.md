# Livermorium contributor instructions

## Identity and publishing

- Never add AI attribution. No AI-generated badges, tool mentions, model names, signatures, promotional footers or AI Co-authored-by trailers. Apply this to commits, pull requests, issues, README files, changelogs, all other documentation, release notes and releases.
- Preserve the user's configured Git identity. Preserve required third-party attribution, notices, copyright headers and licenses.
- Write documentation, commits, issues and pull requests in English.
- Break each task into small, independently verifiable subtasks. Make a focused commit for each completed subtask with a short message describing the change. Keep unrelated edits separate.
- Keep pull request descriptions short and easy to read. Use plain English. Say what changed and why in one or two sentences. Mention essential testing gaps or risks briefly. Skip boilerplate and implementation inventories.
- Use only the official GitHub CLI (`gh`) for GitHub interactions. Use `gh api` for API operations. GitHub MCP, browser automation, third-party GitHub clients and direct HTTP calls to GitHub APIs are prohibited. Ordinary Git is allowed for version control and transport.
- Inspect status, current branch and remotes first. Work on a feature branch. Preserve unrelated work. Never force push, bypass main protection or commit directly to main. Never create a remote repository or publish a release without explicit permission.

## Engineering

- Rust first for processing, validation and scheduling. Keep Kotlin focused on Fabric, RenderPearl, UI and batched JNI. Limit C/C++ to required native SDK wrappers.
- Vulkan first. Reuse the live game instance, device, queues and presentation path. Document any technical requirement for a new device or swapchain before implementing it.
- Prioritize compatibility, performance and image quality. Minimize dependencies and technical debt. Review licenses and redistribution rights before integrating code, assets or SDK binaries. Never bundle a game client, proprietary pack or local cache.
- No mock features in production. Report unavailable features honestly. Record hardware, driver, game version, settings and reproducible evidence for compatibility and performance claims.
- Treat pack data as untrusted. Keep parsing bounded and off the rendering thread. Never submit unvalidated pack code. Avoid per-object JNI. Catch Rust panics at the boundary and check exception paths.
- Document ownership and thread affinity for unsafe calls. Borrow game handles only for their valid lifetime. Release owned objects after the last GPU user completes. Invalidate history on resize, camera discontinuities, reloads and device changes.

## Verification

Keep temporary data, downloaded tools, dependency caches and test packs under the repository's `.tmp/`. Use the environment in README. Keep Cargo.lock and Gradle wrapper checksums current. Run formatting, Clippy, Rust tests and Gradle clean build before handoff. For rendering changes, also exercise a client on a real GPU, including resize, reload and shutdown. Record gaps explicitly. CI artifacts are test builds only.
