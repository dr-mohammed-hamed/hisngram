# Contributing to HisnGram (Puregram)

Thank you for your interest in contributing to **HisnGram**! We welcome improvements, bug fixes, localization updates, and optimizations that align with our mission of providing a clean, safe, and robust Telegram experience.

---

## ⚡ Quick Setup

1. **Fork and Clone**:
   ```bash
   git clone --recursive https://github.com/<your-username>/puregram.git
   cd puregram
   ```
2. **Environment Configuration**:
   ```bash
   cp local.properties.example local.properties
   ```
   Set your Android SDK path and optional credentials inside `local.properties`.
3. **Setup Native Libraries**:
   - **Windows**: `powershell -ExecutionPolicy Bypass -File scripts\setup_prebuilt_so.ps1`
   - **Linux/macOS**: `bash scripts/setup_prebuilt_so.sh`
4. **Compile**:
   ```bash
   ./gradlew assembleAfatDebug
   ```

---

## 🛡️ Architectural Principles & Safety Contracts

All contributions **must** respect the core architectural contracts of HisnGram:

1. **Safety Mission Integrity**:
   - We do **NOT** accept pull requests that re-enable Telegram Stories, in-app WebView browsers, mini-app crypto games, or sponsored ads.
   - The fail-closed design of `ChannelAccessGate` must remain intact.
2. **Code Modularity**:
   - Keep custom HisnGram features cleanly isolated under `org.telegram.messenger.puregram`.
   - Keep hook points into upstream `org.telegram.*` classes minimal, readable, and non-destructive.
3. **Zero Secrets in Code**:
   - Never commit API keys, server tokens, or keystores.
   - Use `BuildVars.java` and `local.properties`.
4. **Design System & RTL**:
   - Never hardcode hex color codes or raw pixel sizes. Use `Theme.getColor(Theme.key_...)` and `AndroidUtilities.dp(...)`.
   - Maintain full Right-to-Left (RTL) Arabic typography and layout parity.
5. **No Main-Thread Blocking**:
   - Database queries (`MessagesStorage`) and network calls must run on dedicated `DispatchQueue` threads, and UI updates must be dispatched via `AndroidUtilities.runOnUIThread()`.

---

## 📝 Submitting a Pull Request (PR)

1. Create a feature branch from `puregram-dev` (`git checkout -b feature/my-feature`).
2. Write concise, conventional commit messages (`feat: ...`, `fix: ...`, `perf: ...`).
3. Ensure the project builds cleanly with `./gradlew assembleAfatDebug`.
4. Submit your PR against the **`puregram-dev`** branch with a clear description of what changed and why.
