# Contributing

Help is welcome, and you do not have to write code.

## Without code

Play with a shader pack and report what looks wrong. AMD, Intel and Linux reports help most, because all testing so far was on one Windows PC with an NVIDIA card.

Include a screenshot, the pack, your graphics card and driver, the Minecraft version and `logs/latest.log`. Check the log for private details first.

## With code

1. Pick a task from the [roadmap](ROADMAP.md). A star marks good first tasks, and **S** means about an evening. Your own ideas are fine too.
2. For anything bigger than **S**, ask first so nobody does the same work twice.
3. Fork the repository, create a branch and build it with the steps in the [README](README.md#build). The first setup takes a while: you need JDK 25, Rust and, on Windows, the Visual C++ build tools.
4. Open a pull request to `main`. In one or two sentences, say what changed, why and how you tested it. A maintainer merges pull requests from forks. Branches in this repository merge on their own once `checks` passes, so open unfinished work as a draft.

Where things are:

| Folder | Contents |
| --- | --- |
| `native/` | Rust: reads packs and translates their shaders |
| `src/main/kotlin/` | Kotlin: rendering, hooks into the game and settings screens |
| `src/test/`, `src/gpuTest/` | Tests without the game, and tests inside it |

[Architecture](docs/architecture.md) explains how a frame is drawn.

## Rules

- Write code, commits and documentation in English.
- Keep each commit to one change.
- Run the README checks before you open a pull request. If you change rendering, look at it in the game too.
- Do not add shader packs, game files or code copied from Iris, Sodium or other mods.
- Do not add AI signatures or `Co-authored-by` lines for AI tools.
- If something does not work or was not tested, say so.

[AGENTS.md](AGENTS.md) has the full rules. Contributions are licensed under [Apache 2.0](LICENSE).
