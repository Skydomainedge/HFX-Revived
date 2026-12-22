# Contributing & Engineering Governance Guide

感谢参与 **HFX-Revived**（HybridFileXfer v4+）的迭代与代码治理。为保障多模块解耦边界清晰、CI 质量门禁有效与发版产物可信，所有人类贡献者与 AI 协作代理均须遵循以下协作规范。

---

## 1. 分支模型与提交红线

- **受保护主分支**：`main` 为唯一受保护发布基线，**严禁直接向 `main` 推送提交**，所有变更必须通过 Pull Request 合入。
- **分支命名规范**：
  - `feat/<scope>-<topic>`：新特性
  - `fix/<scope>-<topic>`：缺陷修复
  - `refactor/<scope>-<topic>`：模块解耦与架构重构
  - `chore/<topic>` / `ci/<topic>` / `docs/<topic>`：工程治理、CI/CD 与文档
- **自动化云端验证**。启用 GitHub Rulesets 并配置仅限本仓库的 PAT 后，经授权的自动化仅可通过工作区的 `hfx_ci_triage.py push-ci --execute` 推送到 `origin` 的 `ci/*` 分支。提交 PR、审阅并合入 `main`，以及正式标签与发布，均由维护者按治理流程处理。
- **严禁绕过检查与破坏历史**：
  - 严禁使用 `git push --no-verify` 绕过校验钩子；
  - 严禁对 `main` 或已发布的 `v*.*.*` 标签执行 `git push --force` / `--force-with-lease` 或删除操作；
  - 严禁向 `upstream`（原上游仓库只读远端）执行推送。
- **PR 标题规范（Conventional Commits，CI 强校验）**：
  - 格式：`<type>(<scope>): <subject>` 或 `<type>: <subject>`
  - 允许 `type`：`feat`、`fix`、`refactor`、`perf`、`test`、`docs`、`build`、`ci`、`chore`、`revert`、`style`
  - 推荐 `scope`：`core`、`pc-engine`、`pc-shell`、`android`、`android-engine`、`android-ui`、`launcher`、`ipc`、`protocol`、`transport`、`discovery`、`adb`、`net`、`scripts`、`ci`、`deps`、`docs`、`release`、`governance`
  - 示例：`refactor(pc-engine): extract session coordinator from PcEngineRuntime`

---

## 2. 模块解耦边界与架构红线

提交 PR 时应尽量保持单模块内聚，并在 PR 模板中如实填写《解耦影响评估》：

| 模块 | 允许依赖方向 | 强制架构红线（由单测 + CI 双重守卫） |
|---|---|---|
| `:core` | 无内部模块依赖 | 最低 Java 17（当前 release 17、major 61）；零 `android.*` / `java.awt.*` / `javax.swing.*` / `PrintStream` |
| `:pc-engine` | 仅 `:core` | 零 `android.*` / `java.awt.*` / `javax.swing.*` / 业务 `PrintStream`；有界关闭零僵尸进程 |
| `:pc-shell` | 仅 `:pc-engine` | 仅保留 CLI 解析与极薄交互壳 |
| `:android` (`engine/`) | 仅 `:core` | 零 `Activity`/`View`/`Widget`/`Toast`/`RecyclerView`/`PrintStream`；永久禁止静态 `HFXServer.instance` |
| `HybridFileXferLauncher` | 通过 `--ipc=stdio` 与引擎通信 | `.NET 8` Release 0 警告（`-warnaserror`）；严禁 Toast `placement="hero"`；必须通过 `--verify-toast-xml` 与 `--verify-job-object` |

---

## 3. 提交 PR 前的本地校验命令

请在发起 PR 前在仓库根目录（`HybridFileXfer/`）执行与本次改动对应的本地验证：

```powershell
# 1. 一键本地格式校验与工程治理审计（YAML / Java / XML / 脚本 / .NET 风格与分析器 / Release 模板）
pwsh -File .github\scripts\check-format.ps1

# 2. Gradle 全量单元测试与核心产物构建（含字节码架构红线守护）
.\gradlew.bat :core:test :pc-engine:test :pc-engine:shadowJar :pc-shell:test :pc-shell:shadowJar :android:testDebugUnitTest :android:assembleDebug --no-daemon

# 3. Win11 Launcher 零警告 Release 构建与双红线自检
dotnet build HybridFileXferLauncher\HybridFileXferLauncher.csproj -c Release -warnaserror
.\HybridFileXferLauncher\bin\Release\net8.0-windows10.0.19041.0\HybridFileXferLauncher.exe --verify-toast-xml
.\HybridFileXferLauncher\bin\Release\net8.0-windows10.0.19041.0\HybridFileXferLauncher.exe --verify-job-object

# 4. Python 验证器与工作流契约测试
python -B -m unittest discover -s .github/scripts -p 'test_*.py' -v
```

CI 的静态审计运行上述 Python 测试，按变更启用 Linux 模块验证和 Windows 验证。Release 的全量 Linux / Windows 验证复用同一工作流。排查失败时可下载当次运行的 JUnit 报告和诊断产物，并记录首次失败及同一提交的重跑结果。

---

## 4. 受控发版流程（严禁本地手动发版）

本项目彻底收回本地手动发版权限，**严禁在本地执行 `gh release create` 或手动上传未经云端 CI 校验的 APK / JAR / EXE / ZIP 产物**。

唯一合法的版本发布闭环如下：
1. **合入受检 PR**。所有拟发版变更通过 PR 合并至 `main`。维护者按项目要求确认 `CI / Required Gate`、`CI / Lint & Security Audit` 和 `PR Governance / Semantic Title` 全部通过，并在 PR Checks 中单独核对 `CI / Lint & Security Audit`。远端强制项的查询端点和日期快照见[治理指南](./docs/GITHUB_GOVERNANCE_SETUP.md#激活前准备确认检查项名称已注册)。
2. **演练验证（推荐）**。在 GitHub Actions 页面选择 `main` 手动触发 `Release` 工作流，使用 `version_tag: v0.0.0-dryrun`、`dry_run: true`。演练执行云端全量验证、打包、`SHA256SUMS.txt` 核验，上传 Actions 预览包，并跳过构建来源证明和 GitHub Release 创建。
3. **由维护者在主分支打语义化标签并推送**。
   ```powershell
   git checkout main
   git pull --ff-only origin main
   git tag -a v4.0.0-alpha.5 -m "Release v4.0.0-alpha.5"
   git push origin v4.0.0-alpha.5
   ```
4. **移交 `github-actions[bot]` 云端构建**。`release.yml` 复用 Linux / Windows 全量验证和只读打包。打包按签名策略生成 APK，组装 Windows x64 ZIP，并生成和核验 `SHA256SUMS.txt`。发布作业再次比对清单，为三项资产生成构建来源证明，按 `.github/RELEASE_TEMPLATES/{RELEASE,PRERELEASE}_TEMPLATE.md`（及可选的 `docs/releases/<tag>.md`）渲染发布说明，再创建 **Draft（草稿）Release**。
5. **人工复核并公开**：维护者按 [docs/releases/README.md](./docs/releases/README.md) 的 5 项复核清单在 GitHub Releases 页面核对 Draft Release 的摘要、Changelog、产物清单与 `SHA256SUMS.txt` 无误后，点击 **Publish release** 一键公开。

G09 的 `attestation-only.yml` 为指定 CI 分支的预览 APK、Windows x64 ZIP 和校验清单生成并验证构建来源证明。该流程使用 Debug APK，默认只读，仅证明作业可以请求 OIDC 令牌并写入证明。正式签名、标签和发布按上述流程执行。

远端分支保护、分支验证证据、Scorecard、标签保护及签名 Secrets 配置详见 [远端治理指南](./docs/GITHUB_GOVERNANCE_SETUP.md)。
