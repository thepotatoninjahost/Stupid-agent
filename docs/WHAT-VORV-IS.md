> **Superseded in part — 27 December 2026.** The current, honest account of what Vorv is, what it does and what it does **not** yet do, is **`docs/REVIEW.md`** at HEAD `d8f07b1`. Two things it names: the learning substrate (ledger, meaning-recall, knowledge web, reasoning, job lessons) is real and in use, but **nothing in the app measures whether Vorv got better**; and the rule "Vorv rents a machine in the cloud, trains there, brings the result back and tests it" has **no code at all** (`docs/RULES-AUDIT.md`, rule 14).

# What Vorv is

> **Update, 25 December 2026.** The owner removed the on-phone model (OmniCoder-9B /
> Qualcomm GenieX) and the on-phone trainer on this date ("training is killed").
> The app is now cloud-only: it must have internet and a provider key to think.
> Everything below was accurate for the 10 December 2026 tree it describes; line
> references to `LocalLlm.kt`, `ModelManager.kt`, `Trainer.kt`, `TrainingWorker.kt`,
> `GpuImport.kt`, `VorvCore.kt` and the "Download"/"Train" screens now point at files
> that no longer exist. See `WORKLOG.md` entry "2026-12-25 (4)".

A plain-language map of this app, for its owner. Written on 10 December 2026 from the code in this repository. No app code was changed. Nothing was built or run: I did not open the app, start a task, or run the tests.

All paths are from the project root. In the proof lines below, a short name like `AgentViewModel.kt:1504` means `app/src/main/java/host/vorv/AgentViewModel.kt`, line 1504. Documents keep their `docs/` path. A "line" is one numbered line in a text file.

## 1. What this app is

Vorv is an Android app with a chat window in front of an AI agent that works on the phone itself. The agent can run commands in a small Linux system carried inside the app, read and write files in a folder you pick, fetch web pages, build small Android apps and install them, keep notes it can recall, and try to repair its own code. The AI that answers is either a cloud model reached with a key you paste, or a 9B model downloaded onto the phone. There is no server of yours in the middle. `README.md:3`, `LinuxSystem.kt:19`, `Llm.kt:188`, `LocalLlm.kt:21`.

## 2. What happens when you type a message and tap send

1. The chat screen passes your text to `send()` in the agent's view model. `AgentViewModel.kt:1504`.
2. If a task is already running, your text is echoed, and either the task stops (if you typed "stop", "cancel" or "abort") or you get a short note telling you to stop it first. `AgentViewModel.kt:1504`, `AgentViewModel.kt:1490`.
3. It asks one question first: is there a brain that can answer right now? `BrainChoice.kt:29`. If no key is saved and no on-phone model is downloaded, it writes the reason into the chat and stops. No model is called. `AgentViewModel.kt:1504`.
4. Your message is added to the chat, shown, and saved to the phone's database. The app marks itself busy. `AgentViewModel.kt:1504`.
5. In the background, it looks through your message for things to remember: your name, a preference, or a "remember that…" sentence. This is pattern matching, not a model call, and a failure here does not stop the task. `AgentViewModel.kt:1569`, `MemoryLearner.kt:31`.
6. It creates a task row, saves a checkpoint so a crash does not lose the work, and starts a small "Working:" notification. `AgentViewModel.kt:1592`.
7. It builds the full prompt. The prompt contains recent chat turns, the memories that match this message, a saved task if you are resuming one, and an outline of the folder you have open. `AgentViewModel.kt:1852`.
8. It picks the engine: the cloud chain, or the on-phone model. `AgentViewModel.kt:1654`, `Llm.kt:232`, `LocalLlm.kt:400`.
9. It hands the prompt to the thinking loop. The loop sends a system message (the rules Vorv must follow) and your prompt to the model. `CognitiveKernel.kt:205`.
10. The loop runs for as many rounds as the task needs. There is no round cap. Each round, the model either asks for a tool by name or gives its final text. `CognitiveKernel.kt:307`.
11. If the model asks for a tool, the loop finds that tool and runs it, and records the call and the result in the database. `CognitiveKernel.kt:529`.
12. A tool with a side effect asks you first. A shell command, for example, shows the exact command and waits for your yes. `ShellTool.kt:116`, `LinuxRunTool.kt:96`.
13. When the model stops asking for tools, its text becomes the answer. Claims can carry citation chips, and a claim with no evidence is marked uncited. `CognitiveKernel.kt:438`.
14. The answer is added to the chat and saved, the task row is marked completed or failed, and a short lesson is written into the memory web. `AgentViewModel.kt:1732`, `AgentViewModel.kt:1758`.
15. If you pressed STOP, or the task hit a time limit, the chat says exactly that. Nothing is reported as done that was not. `AgentViewModel.kt:1490`, `AgentViewModel.kt:2528`.

## 3. The parts of the app

**The chat.** A Compose screen with a message list, a send button, a stop button, and citation chips. It reads one state object and calls the view model. It does not talk to a model itself. `ui/screen/ChatScreen.kt`, `AgentState.kt:1`.

**The brain and the model choices.** Two kinds of brain. A cloud model that speaks the OpenAI chat format, sent from the phone with your key; the default address is OpenRouter and the default model id in the code is the free alias `openrouter/free`. `Llm.kt:188`, `BrainTarget.kt:20`. Or the on-phone model: OmniCoder-9B, Q4_0, 5.31 GB, run by Qualcomm's GenieX library on the phone's NPU, with a CPU fallback. `LocalLlm.kt:16`, `ModelManager.kt:57`. If the chosen provider fails, the cloud chain tries the other providers you hold keys for and names the one that answered. `ProviderChainLlm.kt:98`. The routing decision is in one place, so the header and the send gate cannot disagree. `BrainChoice.kt:29`.

**The built-in Linux computer.** A Debian 12 system in the app's private storage, run unprivileged by proot. It has its own file tree, shell, and package manager. The binary, its loader and the root filesystem travel in the APK; the root filesystem unpacks once on first use. `LinuxSystem.kt:19`, `LinuxSystem.kt:120`. Commands run inside it under your consent. `LinuxSystem.kt:179`, `ShellTool.kt:116`. The Debian build tools (203 MB of packages) are not in the APK; they are downloaded once and checked against apt's published hashes. `LinuxToolchain.kt:14`.

**The builder that makes apps on the phone.** `build_app` takes a folder of Java files with a `Main.java` entry point, compiles it against the Android API with javac, turns the classes into a dex with d8, drops the dex into a template APK, signs it with apksigner, and checks the signature. All of this runs on the phone from files in the APK. `BuildAppTool.kt:25`, `PhoneBuilder.kt:44`, `PhoneBuilder.kt:86`, `PhoneBuilder.kt:140`. `native_test` then installs the APK and taps through steps you give it, using Android's accessibility service. `NativeTestTool.kt:30`.

**The memory and the learning.** Memory has two layers. `memory_write` stores a fact in a table, and `memory_recall` finds it by keyword search; there is no vector/embedding search. `MemoryTools.kt:10`, `MemoryTools.kt:17`, `MemoryTools.kt:127`. A second web of nodes and typed edges is grown from your own words and from finished tasks, and the matching part of it rides in the prompt. `MemoryWebTool.kt:20`, `MemoryLearner.kt:31`. Separately, every interaction becomes a row in a learning ledger. `LearningLedger.kt:15`. When you tap Train, a small transformer written in this app trains on that ledger on the phone, is scored against the generation already serving, and only serves if it wins. `TrainingWorker.kt:43`, `Trainer.kt:220`, `PromotionGate.kt:17`, `VorvCore.kt:57`.

**The self-repair.** On a crash, the app records the crash and its boot trace. `VorvApplication.kt:105`. The next launch can show it, or hand it to the agent, which reads the crash logs and can call `self_fix`. `MainActivity.kt:257`. `self_fix` has the on-phone coder model write a whole replacement class, compiles it with the app's own compiler, checks that every public method and field survived, signs it, and asks you once to approve the plan. `SelfFixTool.kt:189`, `HealingAgent.kt:83`. An approved patch loads at the next start, and a crash in the patched class within 72 hours rolls it back. `HotPatcher.kt:82`, `HotPatcher.kt:377`.

**The projects and files.** Two different folders, and this is worth keeping apart. The first is the folder you pick in the Files tab, which Android lets the app read through a grant; the file tools use only that folder. `FileTools.kt:64`, `FileTools.kt:76`. The second is the app's own computer folder, where `build_app` expects a project and where the built APK lands. `ComputerHome.kt:30`, `ComputerProbe.kt:21`. The project indexer reads the folder you picked, and gives the model an outline plus the nearest code, refreshed at most every ten minutes. `ProjectIndexCache.kt:28`, `AgentViewModel.kt:1852`.

## 4. What it can really do today

These are paths that exist in the code. I ran none of them on a phone. Where the repository's own documents say a path has never been observed on the phone, section 7 says so.

**Talking and thinking**

- Answer a chat message through a cloud model or the on-phone model, and refuse with a reason when neither can work. `AgentViewModel.kt:1504`, `BrainChoice.kt:29`.
- Let the model call tools for as many rounds as the task needs. There is no round cap. `CognitiveKernel.kt:307`.
- Fail over to another provider you hold a key for, and name it in the header. `ProviderChainLlm.kt:98`.
- Stop a running task from the header or by typing "stop". `AgentViewModel.kt:1490`.

**The Linux computer**

- Run a shell command inside Debian 12 under proot, after you approve the exact command. `LinuxSystem.kt:179`, `ShellTool.kt:116`.
- Run the same kind of command through `linux_run`, with the same consent gate. `LinuxRunTool.kt:96`.
- Use apt-get inside the guest, including installing packages, once the build tools are installed and the network is reachable. `ShellTool.kt:36`, `LinuxToolchain.kt:14`.
- Point the guest's web traffic at an app-controlled proxy that refuses private addresses. `LinuxSystem.kt:179`, `GuestEgressProxy.kt:20`.

**Code and apps on the phone**

- Run JavaScript in a sandboxed Rhino interpreter with no file or network access. `JsExecTool.kt:68`.
- Run Python 3.11 in a sandbox that blocks file access, network and subprocesses. `PythonExecTool.kt:38`.
- Run a program through `computer_run`, which delegates to the same Python engine. `ComputerTool.kt:38`.
- Build a Java Android app into a signed APK on the phone. `BuildAppTool.kt:25`, `PhoneBuilder.kt:44`.
- Install that APK and drive its screens through the accessibility service. `NativeTestTool.kt:30`.

**The web**

- Fetch a page and return its text, with HTML stripped. `WebTools.kt:218`, `WebTools.kt:384`.
- Search the web by opening your search page in Vorv's own browser and reading the result links. `WebTools.kt:47`, `WebTools.kt:130`.
- Drive a web page in a WebView harness. `BrowserAutomateTool.kt:60`.
- Test a built web app. `WebTestTool.kt:23`.

**Memory and learning**

- Store a fact and recall it by keyword. `MemoryTools.kt:17`, `MemoryTools.kt:127`.
- Query the knowledge web, and carry its matching part in the prompt. `MemoryWebTool.kt:20`, `AgentViewModel.kt:1852`.
- Mine your messages and finished tasks for notes and lessons. `AgentViewModel.kt:1569`, `AgentViewModel.kt:1758`.
- Train a small on-phone model from the ledger, and promote it only if it beats the one serving. `TrainingWorker.kt:43`, `Trainer.kt:220`, `PromotionGate.kt:17`.
- Import a model trained on a GPU as a zip, grade it on the phone, and keep or refuse it. `AgentViewModel.kt:714`, `GpuImport.kt:157`.

**Repair and self-change**

- Read the crash logs from inside a chat. `CrashLogsTool.kt:39`.
- Have the agent diagnose a crash on the next launch. `MainActivity.kt:257`.
- Replace one of 20 named classes through `self_fix`, at the next app start. `SelfFixTool.kt:189`, `PatchRegistry.kt:44`.
- Roll a patch back automatically after a crash in the class it changed. `HotPatcher.kt:377`.
- Keep the app's process watched by a second process that can restart it. `WatchdogService.kt:51`.
- Read its own source, ask GitHub for a file, push one changed file, watch the build, and offer the new APK to the installer. `SelfUpdateTool.kt:44`, `SelfUpdateTool.kt:134`.

**Phone actions**

- Schedule a reminder that fires later, even if the app is closed. `ScheduleTool.kt:232`.
- Post a notification. `SystemTools.kt:251`.
- Open an app, dial a number, or share, after consent. `SystemTools.kt:130`.

## 5. What it cannot do today, or cannot do without something else

- It cannot answer at all without a cloud key or the downloaded on-phone model. `BrainChoice.kt:29`, `AgentViewModel.kt:1504`.
- The cloud brain needs a key and a network. `Llm.kt:232`.
- The on-phone brain needs the 5.31 GB model downloaded first. `ModelManager.kt:225`, `ModelManager.kt:145`.
- Web search needs no key: it opens the search page address set in Setup in the browser.
- Web fetch needs a network. `WebTools.kt:218`.
- The Debian build tools need a 203 MB download and a network. `LinuxToolchain.kt:14`.
- apt-get inside the guest needs a network. The guard is a proxy, not a wall: the code's own note says a program that ignores the proxy and opens a raw socket is not intercepted. `LinuxSystem.kt:179`, `GuestEgressProxy.kt:20`.
- `build_app` only builds Java, and only from a `Main.java` that extends Activity, into the fixed template APK. `BuildAppTool.kt:25`, `PhoneBuilder.kt:86`.
- It cannot build Vorv itself on the phone; the repository's own document says so. `docs/SELF-UPDATE.md:54`.
- `native_test` needs you to turn on Vorv's accessibility service first. `NativeTestTool.kt:30`.
- Installing an APK needs Android's install permission and its own consent dialog. `app/src/main/AndroidManifest.xml:15`.
- The file tools need a folder you granted; with no folder they fail and say why. `FileTools.kt:76`.
- Self-repair needs the on-phone coder model downloaded; there is no cloud or smaller fallback for writing a patch. `SelfFixTool.kt:189`, `SelfFixTool.kt:194`.
- Self-repair can only touch classes with a named dispatch point: 20 of them. A patch for a screen, storage or the builder would compile, sign, and never run, so the tool refuses it. `PatchRegistry.kt:44`.
- A patch only takes effect at the next app start. `HotPatcher.kt:82`.
- Approving a patch needs a device lock (PIN, pattern or biometric); with none, consent fails closed. `PatchConsent.kt:36`.
- Pushing a code change needs a GitHub token with Contents read and write. `SelfUpdateTool.kt:256`.
- Training needs ledger rows to train on; with none, the run has nothing to learn from. `TrainingWorker.kt:43`.
- The 9B model cannot be trained on the phone. The phone trains its own small models (`VorvCore.kt:57`), and a better 9B can only arrive as a bundle made elsewhere. `GpuImport.kt:157`.
- A reminder is a local notification from WorkManager; it is not an alarm and does not run a task. `ScheduleTool.kt:232`.

## 6. What it is doing right now, as far as the code shows

**When the app starts.** `VorvApplication.onCreate` writes a boot marker, installs the crash handler, loads any approved hot patches, works out whether the last launch crashed, starts the watchdog process, writes the first heartbeat, opens the settings store, the encrypted key store and the database, and cancels any leftover training job. `VorvApplication.kt:105`, `VorvApplication.kt:291`. `MainActivity.onCreate` binds to the watchdog, decides whether to show the crash dialog or start a boot diagnosis, starts the GenieX engine, and checks the notification permission. `MainActivity.kt:124`, `MainActivity.kt:183`, `MainActivity.kt:210`, `MainActivity.kt:257`.

**In the background.** A heartbeat thread writes a timestamp every 5 seconds while the screen is visible and every 60 seconds otherwise. `WatchdogService.kt:57`, `WatchdogService.kt:68`, `VorvApplication.kt:105`. A second process, `:watchdog`, watches that heartbeat and can restart the main app. `app/src/main/AndroidManifest.xml:133`, `WatchdogService.kt:51`. Reminders wait in WorkManager until their time. `ScheduleTool.kt:232`. A crash enqueues a crash-report worker. `VorvApplication.kt:105`. While a task runs, a foreground service keeps it alive. `AgentService.kt:17`.

**What talks to the internet.** Only four things. The cloud model request. `Llm.kt:232`. The web tools. `WebTools.kt:218`, `WebTools.kt:88`. The model download from HuggingFace through GenieX. `ModelManager.kt:225`. The GitHub calls in `self_update`. `SelfUpdateTool.kt:134`. The start-up code I read makes no network call of its own. `VorvApplication.kt:105`, `MainActivity.kt:124`.

**What costs money.** Cloud model calls are billed by whichever provider answers; the code's default is the free alias `openrouter/free`, and a paid model id would be billed per token. `BrainTarget.kt:20`, `Llm.kt:232`. Web search costs only data: it opens a normal search page in the browser and reads it. Downloads and local runs cost only data and battery. GPU training happens off the phone and is not part of the app. `docs/LEARNING.md:57`.

**What stops it.** It stops when the model gives its final answer. It also stops when it repeats the same call five times and asks you (`CognitiveKernel.kt:611`), when three calls to the same tool fail in a row after one warning (`CognitiveKernel.kt:765`), or when the model times out three requests in a row and asks you (`CognitiveKernel.kt:387`). There is no round cap (`CognitiveKernel.kt:307`) and no 5/15-minute task wall (`AgentViewModel.kt:1706`). A 240-second wall on one cloud call, and 30 minutes on one on-phone call, stay; a timed-out call is reported and retried (`CognitiveKernel.kt:379`). While a task runs long, the chat reports rounds done, requests used and time so far (`AgentViewModel.kt:603`). A dead shell trips a circuit breaker for the session. `SessionGrants.kt:122`. STOP cancels the task. `AgentViewModel.kt:1490`.

## 7. Claims I could not confirm

1. **`README.md:7-8` says "no permission to grant".** The Linux system needs no special Android permission, but other parts do ask for grants: a folder (`FileTools.kt:76`), notifications (`app/src/main/AndroidManifest.xml:9`), accessibility (`NativeTestTool.kt:30`), APK install (`app/src/main/AndroidManifest.xml:15`), and a device lock for patch approval (`PatchConsent.kt:36`). Read literally, the sentence is too wide.

2. **`README.md:10` says a fresh install "has a working computer before the first prompt".** The Linux system does unpack from the APK on first use (`LinuxSystem.kt:120`), and APK building works from files in the APK (`PhoneBuilder.kt:68`). But the 203 MB Debian build toolchain is a later download (`LinuxToolchain.kt:14`). So the computer starts, but its full tool set does not exist until a download finishes.

3. **`README.md:23` says it builds APKs "with the bundled d8, apksigner and Kotlin compiler".** The apps it builds are Java, compiled by javac (`PhoneBuilder.kt:86`). The Kotlin compiler is used to compile self-repair patches (`ForgeCompiler.kt:93`). A reader would expect Kotlin apps to be buildable; the builder's own description says Java only (`BuildAppTool.kt:25`).

4. **The default cloud model is described two ways.** `CHANGES.md:326` and `CHANGES.md:509` say the default is `qwen/qwen3-coder`. The code's constant is `openrouter/free` (`BrainTarget.kt:21`), and the comment above it says that is on purpose because the owner will not pay (`BrainTarget.kt:14`). The same file's header still says the default route is "the owner's Qwen3 Coder" (`BrainTarget.kt:4-8`). The code wins, but the repository contradicts itself, including inside one file.

5. **`docs/OWN-COMPUTER.md:57` says "the app's computer is not a Linux box".** That section describes the app before the Debian guest existed. Today the app runs Debian 12 under proot (`LinuxSystem.kt:19`, `LinuxSystem.kt:179`). The document is out of date, not the code.

6. **`docs/LEARNING.md:26` says training runs "with charging + idle + battery-not-low constraints".** The worker's own comment says the opposite: there are deliberately no charging or thermal constraints, and a tap means start now (`TrainingWorker.kt:28`). The code has no charging constraint; the document promises one the owner may be relying on.

7. **The repository says self-repair has never been seen working on the phone.** `docs/OWN-COMPUTER.md:64` says an on-device compile "has not been observed yet", and `docs/SELF-UPDATE.md:3` says no push, download or install has been run. The code paths exist and are described in section 4, but I found no evidence in this repository that a patch has ever loaded and run on the phone, or that a self-push has ever completed. I could not confirm either.

8. **`README.md:3` calls it "autonomous".** The loop has no fixed round cap and no 5/15-minute task wall (`CognitiveKernel.kt:307`, `AgentViewModel.kt:1706`), but it still stops on repeated work, repeated failures or repeated timeouts, and it still asks before any shell command, install, push or self-change (`ShellTool.kt:116`, `SelfUpdateTool.kt:303`). "Autonomous" is true only with those stops attached.

9. **Every test count in the documents.** The repository records runs such as "958 tests, 0 failures" (`CHANGES.md:1`). I ran no build and no test, because this task forbade changing or building the app. None of those numbers is confirmed by me.
