# QPlayer

请用简体中文回复。

本项目基于上游 `TIMER-err/qplayer` 的 `v3.3.0` 底座（Kotlin Multiplatform + Compose），
在 `kmp/` 下包含 7 个模块：`core`（播放核心）、`lyrics`（歌词）、`tempera`（主题基础）、
`shared`（共享界面）、`desktopApp`（桌面壳）、`desktopAudio`（桌面音频）、`androidApp`（安卓壳）。
桌面音频使用 miniaudio + FFmpeg，桌面打包使用 GraalVM 原生程序与安装程序，构建工具为 Gradle。

## 本仓库信息
- 只操作 `SEY0RK/qplayer` 这个 fork，不要 push 到上游 `TIMER-err/qplayer`，不要自动同步上游。
- 默认分支 `master`；临时分支用完必须合并并删除。
- 安卓包名保持 `dev.t1m3.qplayer`，签名证书与 versionCode 策略不得漂移，保证覆盖安装。
- **图标固定不变**：应用图标（Windows ico、PNG、安卓 ic_launcher、标题栏图标）一律保留自家原版（与上游 v2.1.1 一致），不得随上游更新替换；升级上游时须核对图标文件哈希不变。
- 遵守本地磁盘红线：不 clone 整个仓库、不下载大文件，读文件走 GitHub API，构建全在云端完成。

# AI 协作与发布规则（用户 2026-12-24 定稿，优先级最高）

本文件面向所有会修改本仓库的 AI（WorkBuddy、Codex、Claude、Cursor、Copilot 等）。动手前先读完；与仓库里其他说明冲突时，以本节为准。

## 1. 语言与标题
- 所有给人看的文字一律用简体中文：commit 首行、PR 标题与说明、Release 标题与正文、Actions 的 `name` 与 `run-name`、构建摘要、附件说明。
- 不允许英文标题、英文模板、未替换的占位符（例如 `$VERSION`）。
- 代码、注释、日志可以保持英文；文件名用英文 + 数字 + 连字符，避免中文路径。
- 提交信息格式：`类型: 中文一句话`（如 `fix: 修复评论回复楼主判断`）。

## 2. 构建与发布（先验证，后发布）
- 构建工作流只把安装包上传到 Actions artifact，**禁止构建成功就自动创建或更新 Release**。
- 只有用户明确说“这次实机验证合格”后，才运行「发布已验收的构建到 Release」工作流（或由用户确认后手动发布），填写已验证的 Actions 运行网址里的数字和中文说明。
- Release 只保留每个修改阶段的稳定最终版；中间试验版、诊断版、失败版不发 Release（留在 Actions 或清理）。
- Tag 格式：`vYYYY.MM.DD`；同一天第二个用 `-2`、`-3`。标题格式：`vYYYY.MM.DD · 中文一句话`。
- Release 正文固定包含：本次改动 / 下载哪个 / 安装说明（含覆盖安装与回退）/ 验证信息（来源构建、APK SHA-256、签名证书 SHA-256、与上一版对比链接）。
- 稳定版 Release 一律 `prerelease=false`，并把最新稳定版设为 latest；不要删除用户确认保留的阶段稳定版。

## 3. 安卓覆盖安装
- 同一仓库的所有安卓构建必须保持：同一包名（applicationId）、同一签名证书、同一固定 versionCode 与固定 versionName。
- 签名密钥只能从 Actions Secrets / 缓存恢复；禁止自动生成新密钥，禁止回退到 debug 签名；取不到密钥就让构建失败。
- 构建后必须用 apksigner 校验证书 SHA-256 与记录一致。
- 构建标识（日期、构建号、commit）只放 APK 文件名、Release 标题和说明，不要写进 versionCode。
- 未经用户明确要求，不要改包名、签名或版本号策略。

## 4. 分支与 PR
- 不要留下无用途的旧分支。一个任务用短分支（`feat/xxx`、`fix/xxx`）或按用户要求直接在默认分支小步提交；完成后必须合并并删除临时分支。
- 清理任何分支、删除任何 Release 或标签之前，先用中文说明它是干什么的，等用户确认后再删。
- 默认分支保持可构建、可发布；不要把实验提交堆在默认分支。
- PR 说明用中文三段：改了什么 / 为什么 / 怎么验证。

## 5. Actions 规范
- workflow 的 `name` 用中文；顶层加 `run-name`（含中文备注 + 构建编号）；`workflow_dispatch` 的 inputs 写中文说明。
- 步骤名、构建摘要用中文；artifact 名带固定版本和构建号，避免同名。
- 最终下载统一走 Release；Actions artifact 只用于实机验证，不能当作长期下载入口。

## 6. 上游与本地资源
- 未经用户明确要求，不要自动同步或合并上游，也不要 push 到上游仓库。
- 遵守本地磁盘红线：不要 clone 整个仓库、不要下载大文件或大依赖到本地；读文件走 GitHub API，构建全部在 GitHub Actions 云端完成。
- 不要把 token、密码、keystore 写进仓库、日志或回复。

## 7. 不确定就问
- 有任何不确定，先向用户求证；一次只问一个问题；不要猜。
