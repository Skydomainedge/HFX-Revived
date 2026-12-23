# GitHub 远端治理规则激活指南（Branch / Tag Rulesets、Actions 权限与 Secrets）

> **适用仓库**：`Skydomainedge/HFX-Revived`
> **生效边界说明**：本仓库已通过 `.github/` 目录落盘 CI/CD 流水线、PR 治理、Dependabot 与 `CODEOWNERS`，但 **分支保护（Branch Rulesets）、标签保护（Tag Rulesets）、Actions 默认令牌权限及签名 Secrets 无法仅通过仓库文件生效**，必须由仓库管理员在 GitHub 网页端或通过 `gh api` 手动激活。

---

## 激活前准备：确认检查项名称已注册

项目要求以下三项检查通过 PR 验收。若仓库检查历史缺少这些名称，先由维护者发起指向 `main` 的 PR，待 `CI` 与 `PR Governance` 运行后，再按第一节将这些检查绑定到 Ruleset。CI 分支推送可以验证 `CI`，`PR Governance / Semantic Title` 需要 PR 事件。

- `CI / Required Gate`（聚合门禁：统一仲裁变更感知、静态审计、分模块矩阵与 Windows 验证）
- `CI / Lint & Security Audit`（Gradle Wrapper 防篡改、YAML 与 Actions 版本锁定、解耦边界与依赖漏洞审查）
- `PR Governance / Semantic Title`（Conventional Commits PR 标题强制校验）

2026-12-18 查询 GitHub API `repos/Skydomainedge/HFX-Revived/rules/branches/main` 时，生效规则强制 `CI / Required Gate` 和 `PR Governance / Semantic Title`，`strict_required_status_checks_policy` 为 `false`。合并前仍须在 PR Checks 中单独确认 `CI / Lint & Security Audit` 通过。第一节是绑定三项检查并要求分支同步的配置指引。

> [!IMPORTANT]
> 请勿将动态路径过滤的矩阵子 Job（如 `CI / Module (android)` 或 `CI / Windows Engine & Launcher Verify`）直接加入 Required Status Checks，否则纯文档 PR 会因合法跳过而永久处于 Pending 状态。统一绑定上述 3 个常驻固定 Check 即可覆盖全仓门禁。

---

## 一、主分支保护规则（Main Branch Ruleset）

推荐使用 GitHub 新版 **Repository Rulesets**（兼容度更高且与 Tag Rulesets 统一管理）。

### 方式 A：GitHub 网页端逐步配置

1. 打开仓库 **Settings → Rules → Rulesets → New ruleset → New branch ruleset**。
2. 基础信息：
   - **Ruleset Name**：`Protect main branch`
   - **Enforcement status**：`Active`
   - **Bypass list**：
     - 严格模式：留空（连仓库管理员也必须走 PR 合并，杜绝误直推）；
     - 应急模式（可选）：仅添加 `Repository admin` 且限定仅用于 P0 紧急止血。
3. **Target branches**：点击 **Add target → Include default branch**（即 `refs/heads/main`）。
4. **Branch rules** 勾选以下强门禁：
   - [x] **Restrict deletions**（禁止删除 `main`）
   - [x] **Block force pushes**（禁止 `git push --force` / 改写主分支历史）
   - [x] **Require a pull request before merging**：
     - Required approvals：单人维护阶段设为 `0`（仍强制走 PR + CI 门禁）；团队协作阶段升级为 `1` 及以上；
     - [x] **Dismiss stale pull request approvals when new commits are pushed**
     - [x] **Require conversation resolution before merging**
     - [ ] *可选（团队阶段开启）*：**Require review from Code Owners**
   - [x] **Require status checks to pass**：
     - [x] **Require branches to be up to date before merging**
     - 点击 **Add checks**，依次搜索并添加（Source 选 `GitHub Actions`）：
       1. `CI / Required Gate`
       2. `CI / Lint & Security Audit`
       3. `PR Governance / Semantic Title`
   - [x] *推荐（本仓已启用 SSH 签名）*：**Require signed commits**
5. 点击 **Create** 生效。

### 方式 B：使用 `gh api` 一键创建（安装并登录 GitHub CLI 后执行）

```powershell
@'
{
  "name": "Protect main branch",
  "target": "branch",
  "enforcement": "active",
  "conditions": {
    "ref_name": {
      "include": ["~DEFAULT_BRANCH"],
      "exclude": []
    }
  },
  "rules": [
    { "type": "deletion" },
    { "type": "non_fast_forward" },
    { "type": "required_signatures" },
    {
      "type": "pull_request",
      "parameters": {
        "required_approving_review_count": 0,
        "dismiss_stale_reviews_on_push": true,
        "require_code_owner_review": false,
        "require_last_push_approval": false,
        "required_review_thread_resolution": true
      }
    },
    {
      "type": "required_status_checks",
      "parameters": {
        "strict_required_status_checks_policy": true,
        "do_not_enforce_on_create": false,
        "required_status_checks": [
          { "context": "CI / Required Gate" },
          { "context": "CI / Lint & Security Audit" },
          { "context": "PR Governance / Semantic Title" }
        ]
      }
    }
  ]
}
'@ | gh api --method POST repos/Skydomainedge/HFX-Revived/rulesets --input -
```

> 若暂不希望强制所有 Web UI Merge Commit 签名，可先移除上面 JSON 中的 `{ "type": "required_signatures" }` 行（GitHub 网页端合并的 Commit 默认由 GitHub 自动签名，但本地无签名直合或第三方 PR 需提前配置 GPG/SSH 签名）。

---

## 二、版本标签保护规则（Tag Protection Ruleset）

防止任何成员或脚本误删、覆盖或重指已发布的语义化版本标签（`v4.0.0-alpha.4`、`v4.5.0` 等）。

### 方式 A：GitHub 网页端逐步配置

1. 打开 **Settings → Rules → Rulesets → New ruleset → New tag ruleset**。
2. 基础信息：
   - **Ruleset Name**：`Protect SemVer release tags`
   - **Enforcement status**：`Active`
   - **Bypass list**：建议留空（禁止任何人覆盖/删除已发布 Tag）；若同时启用了「Restrict creations」限制仅维护者打 Tag，则将 `Repository admin` 加入 Bypass list（注意同时不要勾错导致随意删 Tag，最佳做法是拆成两条或保持删除/更新无绕过）。
3. **Target tags**：点击 **Add target → Include by pattern**，输入：
   - `v*.*.*`（GitHub fnmatch 模式下会同时匹配正式版 `v4.5.0` 与预发布版 `v4.0.0-alpha.5`）
4. **Tag rules** 勾选：
   - [x] **Restrict deletions**（严禁删除已发布版本 Tag）
   - [x] **Restrict updates**（严禁强推覆盖或移动已有 Tag 指向的 Commit）
5. 点击 **Create** 生效。

### 方式 B：使用 `gh api` 一键创建

```powershell
@'
{
  "name": "Protect SemVer release tags",
  "target": "tag",
  "enforcement": "active",
  "conditions": {
    "ref_name": {
      "include": ["refs/tags/v*.*.*"],
      "exclude": []
    }
  },
  "rules": [
    { "type": "deletion" },
    { "type": "update" }
  ]
}
'@ | gh api --method POST repos/Skydomainedge/HFX-Revived/rulesets --input -
```

---

## 三、GitHub Actions 权限与安全能力配置

### 1. Workflow 默认权限最小化
1. 打开 **Settings → Actions → General**。
2. 在 **Workflow permissions** 区域：
   - 选择 **Read repository contents and packages permissions**（最小权限默认只读）；
   - **取消勾选** `Allow GitHub Actions to create and approve pull requests`（除非后续明确引入自动发 PR 机器人）。
   - `ci.yml`、共享验证和打包工作流均使用 `contents: read`。`pr-governance.yml` 仅在同仓库 PR 的 `auto-label` 作业增加 `pull-requests: write`。
   - `release.yml` 的 `build-and-publish` 作业声明 `contents: write`、`id-token: write` 和 `attestations: write`。正式发布步骤使用这些权限生成构建来源证明并创建 Release。使用 `dry_run: true` 时跳过证明和创建 Release，作业声明的权限仍相同。
   - `attestation-only.yml` 的验证和打包只读，仅证明作业增加 `id-token: write` 和 `attestations: write`。该分支流程以 Debug APK 运行，无 `contents: write`，也不接收正式签名 Secrets。
3. 在 **Fork pull request workflows from outside collaborators** 区域：
   - 保持 **Require approval for first-time contributors**（防止陌生 Fork PR 未经审查消耗 Runner 资源）。

### 2. 开启依赖图与安全审计
1. 打开 **Settings → Security → Code security**（或 Advanced Security）。
2. 确认开启：
   - **Dependency graph**（`actions/dependency-review-action@v5` 依赖此项）
   - **Dependabot alerts**
   - **Dependabot security updates**
   - **Dependabot version updates**（自动读取 `.github/dependabot.yml`）

---

## 四、Release 签名 Secrets 配置清单

`.github/workflows/release.yml` 对 Android APK 实行分级强门禁策略：
- **配置了下方全部 4 项 Secrets**：云端执行 `:android:assembleRelease` + `zipalign` + `apksigner sign` + `apksigner verify`，产出正式签名 Release APK。
- **未配置 Secrets**：
  - 预发布 Tag（如 `v4.0.0-alpha.5`、`v4.5.0-rc.1`）与 Dry-run 演练：允许显式回退产出 `:android:assembleDebug`，并在 Release Notes 顶部插入醒目「Debug 签名预览版」警示；
  - 正式稳定版 Tag（如 `v4.5.0`，不含 `-` 后缀）：**流水线直接失败拦截**，防止误发未签名或 Debug 正式包。

### 配置路径
**Settings → Secrets and variables → Actions → Repository secrets → New repository secret**

| Secret 名称 | 说明与格式 | 必填阶段 |
|---|---|---|
| `ANDROID_KEYSTORE_BASE64` | Android 正式发布 Keystore（`.jks` / `.keystore`）文件的单行 Base64 字符串 | 正式稳定版 `vX.Y.Z` 必填；预发布可选 |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore 仓库密码 | 同上 |
| `ANDROID_KEY_ALIAS` | 签名密钥别名（Alias） | 同上 |
| `ANDROID_KEY_PASSWORD` | 对应 Alias 的密钥密码 | 同上 |

### 本地安全生成 `ANDROID_KEYSTORE_BASE64`（PowerShell，勿提交至 Git）

```powershell
# 1. 如尚未拥有发布密钥，使用 JDK keytool 在仓库目录外安全生成（示例存放于用户加密备份目录）
keytool -genkeypair -v -keystore "$HOME\hfx-release.jks" -keyalg RSA -keysize 4096 -validity 10000 -alias hfx-release

# 2. 转为单行 Base64 并直接复制到剪贴板（切勿保存至仓库目录内）
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\hfx-release.jks")) | Set-Clipboard
```

> [!CAUTION]
> 请务必离线多重备份 `.jks` 原始文件与密码，严禁将 `.jks` 或 Base64 文本写入仓库内任何文件；`ci.yml` 与 `release.yml` 均内置了密钥文件追踪拦截检查。

---

## 五、预置模块标签（配合 `.github/labeler.yml`）

首次启用自动打标前，建议用以下命令一次性创建规范的模块标签与统一配色（已存在时自动更新颜色与描述）：

```powershell
$labels = @(
  @{ name = "module:core";           color = "0052CC"; desc = "Shared :core Java 17 transport engine & protocol" },
  @{ name = "module:pc-engine";      color = "1D76DB"; desc = "PC headless engine (:pc-engine)" },
  @{ name = "module:pc-shell";       color = "5319E7"; desc = "PC thin CLI shell (:pc-shell)" },
  @{ name = "module:android-engine"; color = "0E8A16"; desc = "Android headless foreground engine layer" },
  @{ name = "module:android-ui";     color = "2EA44F"; desc = "Android UI shell, resources & legacy tasks" },
  @{ name = "module:launcher";       color = "6F42C1"; desc = "Win11 .NET 8 Toast & Job Object host" },
  @{ name = "area:ipc-contract";     color = "D93F0B"; desc = "Cross-end JSON-RPC / HFX protocol / AIDL contract" },
  @{ name = "area:native-jni";       color = "B60205"; desc = "Android NDK / CMake JNI native code" },
  @{ name = "area:scripts";          color = "FBCA04"; desc = "Windows launcher & SHA-256 verification scripts" },
  @{ name = "ci/cd";                 color = "006B75"; desc = "GitHub Actions workflows & CI/CD governance" },
  @{ name = "area:deps";             color = "0366D6"; desc = "Build system & third-party dependency updates" },
  @{ name = "documentation";         color = "0075CA"; desc = "Docs, rules, templates & guides" },
  @{ name = "breaking-change";       color = "B60205"; desc = "Breaking wire protocol, IPC, or CLI change" },
  @{ name = "ignore-for-release";    color = "EDEDED"; desc = "Exclude PR from auto-generated Release Notes" }
)

foreach ($l in $labels) {
  gh label create $l.name --color $l.color --description $l.desc --force --repo Skydomainedge/HFX-Revived
}
```

---

## 六、上线验收清单

1. 维护者用 Conventional Commits 标题发起指向 `main` 的 PR。首次配置且检查名称尚无历史时，等此 PR 注册检查名称后再绑定。
2. 按前三节配置或核对 GitHub Rulesets 和 Actions 权限。启用 Rulesets 并配置仅限本仓库的 PAT 后，经授权的自动化可用 `hfx_ci_triage.py push-ci --execute` 向 `origin` 推送 `ci/*` 云端验证分支。
3. 维护者确认 PR 的三个项目验收项全部通过，单独核对 `CI / Lint & Security Audit`，并完成必要审阅后手动合并。按变更核对 Linux 模块和 Windows 作业，纯文档变更允许按规则跳过。同仓库 PR 可核对自动标签与模块边界摘要。
4. 合并后跟踪默认分支首次每周 Scorecard 运行。在 **Actions → Release → Run workflow** 中选择 `Branch: main`、`version_tag: v0.0.0-dryrun`、`dry_run: true`，下载 `release-bundle-v0.0.0-dryrun` 并核验 APK、Windows x64 ZIP 与 `SHA256SUMS.txt`。演练仅上传 Actions 产物，跳过来源证明和 Release 创建。
5. 正式版本由维护者在受保护的 `main` 上推送 SemVer 标签。发布工作流执行 Linux / Windows 全量验证和只读打包，发布作业核对最终 APK、Windows x64 ZIP 与 `SHA256SUMS.txt`，再为这三项资产生成构建来源证明并创建 Draft Release。维护者复核后手动公开。

## `ci-build` 集成与 GitHub Auto Merge

`ci-build` 用于汇集和验证待集成变更。经批准的自动化可在已有授权范围内，从工作分支向 `ci-build` 创建 PR，集成完成后再从 `ci-build` 向 `main` 创建 PR。两阶段均使用 Conventional Commits 标题，保持第三节所述的 Actions 默认只读权限。

仓库已允许 Auto Merge 时，自动化可为符合条件的 PR 启用自动合并。启用前须单独确认目标分支规则未强制的项目验收项（如 `CI / Lint & Security Audit`）已通过。GitHub 仅在目标分支要求的检查、审阅及讨论解决等条件全部满足后执行合并。自动化不得绕过三项项目检查、必要审阅或分支保护。

## G08 / G09 云端分支验收快照

2026-12-18 的验收记录对应 `ci/v4.5-0-ci-v2-g08-g09` 推送提交 `b837a115d9220aa987e6fa9b01e7ed33e8093e6d`，累计范围包含 M-0a 至 M-0c 和前序 CI 治理。截至该快照，仍待维护者发起 PR、确认三个项目验收项并完成审阅。正式签名和发布按上一节执行。

| 分支运行 | 验收结果 |
| --- | --- |
| [CI](https://github.com/Skydomainedge/HFX-Revived/actions/runs/50312436406) | 静态审计、Linux 模块、Windows 验证和 Required Gate 在同一提交的第 2 次运行通过。首次运行未能解析 Shadow 插件 9.6.1。 |
| [Attestation-only G09 Verification](https://github.com/Skydomainedge/HFX-Revived/actions/runs/50312436264) | 第 2 次运行通过。首次运行的 Linux 配对测试读到空接口列表，仍需跟踪其波动。[证明作业](https://github.com/Skydomainedge/HFX-Revived/actions/runs/50312436264/job/155200511771)按仓库、分支 ref、提交 SHA 和签名工作流逐项验证 APK、ZIP 和清单。 |
| [Scorecard CI](https://github.com/Skydomainedge/HFX-Revived/actions/runs/50312436307) | 首次运行生成 [SARIF](https://github.com/Skydomainedge/HFX-Revived/actions/runs/50312436307/artifacts/17234615192)（2026-12-25 14:11 UTC 到期），覆盖本地 7 项及在线仓库 2 项。记录的发现为 Gradle Wrapper JAR、未检测到安全策略文件、最近 30 个变更中未检测到获批审阅。维护者审阅 PR 时需评估这些发现。 |

`attestation-only.yml` 与 `scorecard-ci.yml` 均由指定分支的路径匹配推送触发。G09 复用全量验证和打包，仅生成 `v0.0.0-ci.<run number>` 预览资产及证明。`scorecard-ci.yml` 固定 Scorecard CLI 版本并校验下载的 SHA-256，从触发提交读取策略文件并按其中九项检查分析该 SHA。`scorecard.yml` 保留默认分支每周只读扫描及手动触发。两条 Scorecard 工作流均将 SARIF 保存为 Actions 产物 7 天，运行通过表示报告已生成。
