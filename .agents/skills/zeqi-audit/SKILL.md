---
name: zeqi-audit
description: >-
  Run a read-only pre-release or post-milestone repository audit for ZeQi
  (deterministically verifying release hygiene first, then checking dead code
  candidates, dependency/bundle bloat, public documentation drift, and local
  planning ledger staleness). Use when the user asks for a pre-release audit,
  repo health check, dead-code/doc-drift review, or post-iteration cleanup
  candidates. Do not use for routine small edits or automatic refactoring.
---

# ZeQi 只读仓库体检（发版前 / 阶段收口用）

## 硬边界（必须严格遵守）

1. **按调用场景区分只读与文档自修正**：
   - **独立调用（日常阶段体检 / 用户要求只读审查）**：严格只读，严禁修改、删除、新建或格式化任何仓库文件及本地 `plans/` 台账；所有改动必须由维护者确认后另行执行。
   - **嵌入正式发版 SOP（`AGENTS.md` 第 5 节第 3 步）**：对于事实确凿的公开文档/过时能力表述漂移（如 `README.md`、`doc/*.md` 仍写旧限制而新版本已落地对应功能），**直接原地自动修正并复跑 `-HygieneOnly`**，不打断发版流水线；对死代码删除、高风险代码重构、依赖异常膨胀或 `-HygieneOnly` 失败等阻断项，仍须暂停等待维护者确认。无阻断项时继续无人值守推进封板、打包签名、冒烟、`-DryRun`、Draft 草稿创建、云端 macOS 打包验收与社区（Issues/PR/Discussions）只读收尾巡检，最终在草稿就绪晨报中一并汇总呈现。
2. **增量聚焦，禁止盲扫与重型构建**：默认以「上一个正式版 Tag → `HEAD`」为分析区间（或按用户指定范围），仅审查本轮触及的模块与相邻旧实现；严禁触发全量 `./gradlew test`、`next build` 或完整桌面打包。
3. **结合择栖语境降噪**：提名疑似死代码时，主动排除以下合法隐式依赖，拿不准的一律标「需人工核实」，禁止给低证据项标「可直接删」：
   - Spring 注解驱动入口（`@Scheduled`、`@EventListener`、反射构造/序列化字段）；
   - SQLite 迁移脚本、`BuildCleanTemplateDb` 字典白名单与旧版历史数据兼容兜底；
   - 带 `[PIT-XX]` 注释的平台兼容防御代码；
   - `privacy-mask` / `privacy-mask-strong` 隐私遮蔽类与 Next.js App Router 约定文件名。

## 执行步骤

### 1. 先跑确定性卫生检查（0 猜测）

- Windows 执行：`.\scripts\publish-release.ps1 -HygieneOnly`
  （Linux/macOS 可对照脚本中的 `Assert-VersionSync` 与 `Assert-RepoHygiene` 执行等效只读核查。）
- 记录单源版本号一致性、敏感文件、本机路径泄露、`gradle.properties` 代理、公开文档零系统 Emoji 与 `gradlew` 权限/换行的原始结果；若有失败项直接置顶标红。

### 2. 锁定增量范围与依赖/包体变化

- 查询最近正式版 Tag（不含 `-` 预发布后缀）：
  `git tag --list 'v*' --sort=-v:refname`
- 汇总区间改动：
  `git log <baseTag>..HEAD --oneline` 与 `git diff --stat <baseTag>..HEAD`
- 检查以下依赖清单在本区间是否有新增重量级依赖或残留废弃依赖（守住便携包体积底线）：
  - `build.gradle.kts`
  - `front/package.json`
  - `desktop/src-tauri/Cargo.toml`

### 3. 三项语义审计（只读）

1. **死代码与冗余提名**：围绕本轮重构/替换涉及的目录，排查已停用但遗留的旧组件、孤立接口、无人调用的工具函数或废弃配置项；每条必须注明代码位置、引用检索依据与误删风险（低/中/高）。
2. **公开文档与更新口径漂移**：对照 `git log <baseTag>..HEAD`，检查 `README.md`、`doc/*.md`、`doc/更新日志.md` 与 `front/lib/brand.ts`（`CHANGELOG`）：
   - 是否有显著新增/变更能力未反映到文档，或旧截图/旧说明已与当前界面不符；
   - 面向普通用户的更新日志是否混入了未公开的 beta 往返试错、内部复审过程、底层实现术语或系统 Emoji。
3. **本地台账核对（仅在本地存在 `plans/` 时执行）**：
   - 检查 `plans/real-env-pitfalls.md`：有无长期停留在「待复核」或已被本轮代码消除却仍标「有效」的 `[PIT-XX]`；
   - 检查 `plans/tester-retest-checklist.md`：有无尚未闭环的「待复测」项需要发版前同步测试员；
   - 若仓库本地不存在 `plans/` 目录，直接注明「本地无 `plans/`，已跳过」。

## 输出格式（固定五段，简明呈现）

1. **确定性脚本体检结果**：一句话结论 + 失败明细（若全部通过直接一行带过）。
2. **死代码与依赖/体积候选清单**：Markdown 表格，列为 `位置 | 疑似原因 | 误删风险 | 建议动作`（无发现则写「本区间未见高置信度候选」）。
3. **公开文档与更新日志漂移**：Markdown 表格，列为 `文件 | 漂移点 | 建议调整方向`。
4. **本地台账提醒与未覆盖范围**：列出待复核 `[PIT-XX]`、待复测收口项，并写明本次增量体检的基准 Tag 及未扫描边界。
5. **优化建议汇总与下一步确认**：
   - **独立体检模式**：将值得落地的事项按优先级收束为 **带编号的行动清单**（区分「现在可顺手处理」与「留待正式发版前处理」，每条一句话写清改动点与收益，无有效建议则直说「当前状态干净，无需改动」），末尾明确询问：**「以上报告仍为只读。如需现在落地，请直接回复编号（例如“处理 1、2”），未点到的项保持不动。」**
   - **正式发版 SOP 嵌入模式**：已自动修正的过时公开文档改动与非阻塞提醒直接记入发版晨报，无阻断项时不中断流程，由主流程一路推进至 Draft 草稿与云端 macOS 资产就绪后一并呈交维护者核对 Publish。
