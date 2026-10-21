# Local Coding Agent for IntelliJ (Ollama + Qwen)

Same features as the VS Code extension, as a JetBrains plugin (IntelliJ IDEA, PyCharm, WebStorm, Android Studio... any IDE based on 2024.2+ with the bundled JCEF browser).

* **Chat tool window** on the right, streaming answers, model picker, light/dark theme follows the IDE.
* **Ask mode**: read-only. The model lists/reads your project files via tool calls.
* **Agent mode**: `edit_file` (precise find/replace, exact+unique match), `create_file`, `run_command`.
  Every change appears as a diff card: **Approve / Reject** -> after approval **Undo** (and *View full diff*).
  Commands need approval too (they cannot be undone). **Stop** cancels pending approvals and kills a running command.
* Edits go through the editor Document, so they keep your caret and also land in the normal IDE undo history.
* Tools menu > Local Coding Agent: Open, New Chat, Select Model, Optimize File & Generate Tests, Raise Pull Request (needs `git` + `gh`).
* Settings > Tools > Local Coding Agent: Ollama URL, default model, keep_alive, num_ctx, disable-thinking, default mode.

## Build

Requires JDK 21 and internet access (Gradle downloads the IntelliJ SDK the first time, ~1 GB).

    ./gradlew buildPlugin        # -> build/distributions/local-coding-agent-intellij-0.1.0.zip
    ./gradlew runIde             # start a sandbox IDE with the plugin
    ./gradlew coreTest           # IDE-independent tests (fake Ollama server)

## Install

Settings > Plugins > gear icon > **Install Plugin from Disk...** > choose the zip from `build/distributions` > restart.
Then open the **Local Coding Agent** tool window (right edge) or Tools > Local Coding Agent > Open.

## Notes

* Default model is `qwen3:14b`; for Qwen3-Coder use `qwen3-coder:30b`. Pick it in the chat header.
* If the tool window says JCEF is unavailable: Help > Find Action > "Choose Boot Java Runtime for the IDE" and pick a JetBrains Runtime *with JCEF*.
* Layout: `core/` is plain Java (no IDE classes): Ollama client, tools, sandbox, approvals, undo. `ide/` is the thin IntelliJ glue. `resources/web/chat.html` is the UI.
