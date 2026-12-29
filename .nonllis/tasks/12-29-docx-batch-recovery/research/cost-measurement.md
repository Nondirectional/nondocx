# 第三期备份恢复成本实测与默认策略复核（F1）

[PRD](../prd.md) · [设计](../design.md) · [规划期初测](baseline.md) · 测量日期 2026-12-29 · 本机 Linux（x86_64），Temurin JDK `21.0.12.1`（Eclipse Adoptium），POI 5.2.5。

## 1. 可复现命令

显式运行的测量类为 `nondocx-toolkit/src/test/java/io/github/nondirectional/docx/toolkit/CompilerRecoveryCostProbe.java`（类名不以 `Test` 结尾，日常 `mvn verify` 默认 Surefire 扫描**不会**运行它）：

```sh
mvn -B -ntp -pl nondocx-toolkit -am -Dtest=CompilerRecoveryCostProbe -Dsurefire.failIfNoSpecifiedTests=false test
```

本报告记录的是**第二轮（评审 P3-3 修正后）原样命令实测**结果：**BUILD SUCCESS**（Surefire XML `tests=1, failures=0, errors=0, skipped=0`，`time=401.864` 秒 ≈ 6.7 分钟；16 个子 JVM 固定 `-Xms256m -Xmx768m`）。机器汇总原表与 Surefire XML 另留档于本会话 `/tmp/probe-evidence/`（仓库内下表已完整留档，target 目录不入库）。首轮评审（`del_8g139l_swfh`）指出探针原先 `compiler-tools` 未追踪生产内部备用树、且 `bytes-restore` 长轮未做真实字节备份（P3-3），本轮已修正后重跑全部通过，并新增 `备用打开/泄漏` 列使追踪非空可核。

## 2. 测量方法与正确性闸门

- **独立进程与固定参数**：4 个样本 × 4 个策略 = 16 个子 JVM，每个固定 `-Xms256m -Xmx768m`（实测 init/max 堆 256/768 MiB）。成功和第二条故障**使用同一批 2 个 `insert position=end` ops**（`乙追加`、`最后一条`）；故障仅通过测试专用 `XWPFDocument#createParagraph` 计数子类在第二次建段 `super.createParagraph()` 已入树后抛 `IllegalStateException` 开启。成功、故障各预热 3 次、各测 9 次（即每子 JVM 短测量迭代共 12+12=24 轮，每轮预演另计但不触发备份），随后再跑长轮（5 轮预热 + 25 轮沉降实测）。
- **四个策略**：
  - `in-place`：批前不备份，在 `PatchEngine` 原树上直接执行（无保护对照，不构成生产开关）。
  - `bytes-restore`：批前只 `save(OutputStream)` 存字节数组，失败后于故障点 `Docx.open` 打开字节恢复。
  - `preopen-standby`：批前序列化并预开 `Docx.open` 备用树（本期默认策略原型），失败后直接换入已打开的备用树。
  - `compiler-tools`：生产 `CompilerTools.editDocument` 端到端（含严格预检、批前预开备用树、执行/恢复、写入记录、快照失效与成功路径 10 项 `qualityPostCondition` 质检及回执构造）。
- **样本构成**：基线两档 `text-120`（120 段 / 1 表 / 0 图 / 2 项批注 / 1 条修订）与 `text-3000`（3000 段 / 1 表 / 0 图 / 2 项批注 / 1 条修订，精确 `段/表/图/批注项/修订` 见下表），`images`（压缩包 4,334,762 字节约 4.33 MB，12 张 PNG + 1 表格，正文段数按 `段/表/图/批注项/修订` 列为 `13/1/12/0/0`）与 `tracked-comments`（`300/0/0/60/30`：300 段、60 项批注条目、30 条修订插入）。
- **强制正确性断言（每个子 JVM 内逐轮校验，父进程解析结果再断言，不通过即非零退出/断言失败使测试失败）**：
  1. 预演零备份：`dryRun=true` 显式传 `beforeExecute` 计数回调也断言调用 0 次（`dryRunBackupCalls=0`）；
  2. `in-place` 对照故障组必须保留 2 个额外残留段且不等于批前基准（证明故障确在第二条 op 局部写入后触发）；
  3. 三个保护策略故障组必须恢复到批前 OOXML 段落 `<w:t>` 文本序列一致（直接读 XML `<w:t>`，规避 `w:ins` 的 live/reopen `text()` 差异），且经 `Document.saveAtomically` 落盘 + `Docx.open` 重开后仍一致、残留段为 0；成功组恢复后段数与文本正确且两段追加就位；
  4. 备用树释放非空可核：`StandbyTracker` 只持 `WeakReference<Document>` 记录已打开的备用树（避免追踪器自身把 POI 树钉在堆里）；短测量轮的非工具原型策略追踪探针自建备用树，`compiler-tools` 通过 `CompilerTools.setBatchRecoveryFactory` 包内接缝覆写 `BatchRecovery.openStandby`/`closeQuietly` 追踪生产实际打开的备用树（打开时 `onOpen`，释放/关闭时按身份幂等 `markClosed` 后关闭，移交会话的备用在轮末统一 `release` 关闭一次）；长轮另用独立 `StandbyTracker` 追踪并在长轮内要求零泄漏。结果同时记录 `standbysOpened` 与 `standbysLeaked`，父进程对 `preopen-standby` 与 `compiler-tools` 强制断言 `standbysOpened > 0`（非空计数！）且全部策略 `standbysLeaked == 0`、长轮内泄漏数也为 0（单独抛错）；
  5. 长轮内存：同一活会话先跑 5 轮预热、3 次 `System.gc()` + 120ms 间隔沉降测基线（同时记 Old Gen 池用量），随后同一活会话连续 25 轮**各自策略真实轮次动作**（`preopen-standby` 每轮序列化+预开备用树并关闭、`bytes-restore` 每轮真实序列化完整备份字节后原地写、`compiler-tools` 每轮走完整 `editDocument` 正式调用）后再沉降，断言 `max(总堆增量, Old Gen 增量) < 32 MiB`；`tempFilesLeft=0`（保存目录无暂存文件残留）。

## 3. 实测原始结果（第二轮，含非空 `备用打开/泄漏` 计数）

| 样本 | 策略 | 压缩字节 | 段/表/图/批注项/修订 | 成功总耗时中位/最大(ms) | 故障总耗时中位/最大(ms) | 准备中位(ms) | 故障执行中位(ms) | 恢复中位(ms) | 保存+重开中位(ms) | 成功/故障堆增量峰值(MiB) | 进程峰值RSS(MiB) | 长轮堆增长(MiB) | 故障恢复/残留段 | 备用打开/泄漏 |
|---|---|---:|---|---|---|---:|---:|---:|---:|---|---:|---:|---|---:|
| text-120 | in-place | 5516 | 120/1/0/2/1 | 1.03/1.91 | 1.03/2.33 | 0.00 | 1.03 | 0.00 | 6.98 | 7.00/3.00 | 223.00 | 0.09 | 否（无保护对照）/2 | 0/0 |
| text-120 | bytes-restore | 5516 | 120/1/0/2/1 | 5.05/6.30 | 7.46/8.95 | 4.04 | 0.79 | 2.65 | 5.88 | 11.00/6.00 | 232.00 | 0.09 | 是/0 | 0/0 |
| text-120 | preopen-standby | 5516 | 120/1/0/2/1 | 7.20/8.93 | 8.03/9.35 | 7.30 | 0.70 | 0.02 | 6.26 | 13.00/7.00 | 270.00 | 0.10 | 是/0 | 54/0 |
| text-120 | compiler-tools | 5516 | 120/1/0/2/1 | 10.83/13.01 | 7.27/9.39 | - | - | - | 6.28 | 19.00/5.00 | 322.00 | 0.11 | 是/0 | 54/0 |
| text-3000 | in-place | 27961 | 3000/1/0/2/1 | 89.33/100.69 | 93.75/288.84 | 0.00 | 93.75 | 0.00 | 39.52 | 153.51/162.76 | 484.00 | 0.09 | 否（无保护对照）/2 | 0/0 |
| text-3000 | bytes-restore | 27961 | 3000/1/0/2/1 | 102.68/196.16 | 129.65/352.01 | 13.66 | 101.93 | 14.36 | 42.08 | 155.79/200.52 | 592.00 | 0.09 | 是/0 | 0/0 |
| text-3000 | preopen-standby | 27961 | 3000/1/0/2/1 | 109.35/133.74 | 105.47/120.13 | 23.17 | 82.49 | 0.03 | 33.02 | 172.25/157.00 | 455.00 | 0.09 | 是/0 | 54/0 |
| text-3000 | compiler-tools | 27961 | 3000/1/0/2/1 | 325.68/369.27 | 108.28/132.47 | - | - | - | 47.01 | 179.62/171.60 | 500.00 | 0.10 | 是/0 | 54/0 |
| images | in-place | 4334762 | 13/1/12/0/0 | 1.00/1.46 | 0.89/1.08 | 0.00 | 0.89 | 0.00 | 98.63 | 20.00/16.00 | 268.00 | 0.09 | 否（无保护对照）/2 | 0/0 |
| images | bytes-restore | 4334762 | 13/1/12/0/0 | 83.78/85.95 | 98.38/100.69 | 81.94 | 0.76 | 15.65 | 113.00 | 45.00/54.00 | 336.00 | 0.10 | 是/0 | 0/0 |
| images | preopen-standby | 4334762 | 13/1/12/0/0 | 99.66/117.71 | 99.18/102.92 | 98.51 | 0.59 | 0.03 | 113.80 | 62.00/54.00 | 364.00 | 0.16 | 是/0 | 54/0 |
| images | compiler-tools | 4334762 | 13/1/12/0/0 | 92.03/98.85 | 84.36/95.52 | - | - | - | 97.63 | 50.00/38.00 | 382.00 | 0.17 | 是/0 | 54/0 |
| tracked-comments | in-place | 8604 | 300/0/0/60/30 | 1.99/2.50 | 1.91/2.54 | 0.00 | 1.91 | 0.00 | 8.70 | 11.00/5.00 | 246.00 | 0.09 | 否（无保护对照）/2 | 0/0 |
| tracked-comments | bytes-restore | 8604 | 300/0/0/60/30 | 6.94/9.06 | 9.88/12.19 | 5.06 | 1.61 | 2.97 | 7.50 | 14.00/10.00 | 270.00 | 0.10 | 是/0 | 0/0 |
| tracked-comments | preopen-standby | 8604 | 300/0/0/60/30 | 8.53/13.25 | 9.14/13.30 | 7.52 | 1.58 | 0.02 | 6.60 | 18.00/10.00 | 333.00 | 0.10 | 是/0 | 54/0 |
| tracked-comments | compiler-tools | 8604 | 300/0/0/60/30 | 16.50/18.69 | 9.86/11.78 | - | - | - | 8.92 | 27.00/8.00 | 342.00 | 0.11 | 是/0 | 54/0 |

运行环境：JDK `21.0.12.1`（Eclipse Adoptium），固定 JVM 参数 `-Xms256m -Xmx768m`（实测 init/max 堆 256/768 MiB）。


采样口径：
- `in-place` / `bytes-restore` / `preopen-standby` 成功总耗时 = 准备 + 执行；故障总耗时 = 准备 + 执行（至抛错）+ 恢复（纯三阶段之和，不含计时后的验证开销）。`compiler-tools` 总耗时为生产 `editDocument` 一次调用端到端（内部含预检、备份、执行或恢复与回执），分项列记 `-`。
- 保存+重开耗时单独测量 `Document.saveAtomically(Path)` 落盘并 `Docx.open` 重开验证，不计入上面执行/恢复列；恢复类断言在重开后再次核对段落 OOXML 文本序列（`<w:t>`，规避 `w:ins` 的 live/reopen `text()` 差异）。
- 堆增量：每轮 `System.gc()` 后记录起点堆用量，以约 2ms 间隔采样 `MemoryMXBean` 堆用量取相对起点最大增量（可能漏短峰、受 GC 影响，口径与规划期初测一致）。进程峰值 RSS 取 `/proc/self/status` 的 `VmHWM`（自子进程启动累计的峰值常驻内存，含种子加载与预热）。
- 长轮检查：会话先跑 5 轮预热，连续 3 次 `System.gc()` 沉降后测起点，同一活会话连续 25 轮各自策略的真实轮次写入（`preopen-standby` 每轮序列化+预开备用树后关闭，`bytes-restore` 每轮真实序列化字节数组后执行原地写，`compiler-tools` 每轮走完整 `editDocument` 调用）后再沉降测堆增长（同时核对 Old Gen 池，取两者较大值，上限 `<32 MiB` 用于捕捉备用 POI 树未释放）。`备用打开/泄漏` 用弱引用计数（不强引用持有已关闭树）核对所有追踪到的备用树均已关闭：非工具原型策略仅追踪探针自建备用树，`compiler-tools` 另通过 `setBatchRecoveryFactory` 接缝追踪生产 `BatchRecovery.openStandby` 打开及移交/释放的备用树；`tempFilesLeft` 核对保存目录无残留暂存文件。

### `备用打开/泄漏` 计数说明

- `preopen-standby` 与 `compiler-tools` 的 `备用打开/泄漏` 全部为 **`54/0`**：短测量 `12` 次成功 + `12` 次故障 = `24` 次预开备用树（每次成功未用备用或故障移交/释放后均已关闭），加长轮 `5` 预热 + `25` 实测 = `30` 次预开并释放，总计 `24 + 30 = 54` 次打开、**`0`** 次泄漏。`compiler-tools` 的 54 次正是生产 `BatchRecovery.openStandby` 真实打开的数量，不再是未接追踪的空零。
- `in-place` 与 `bytes-restore` 按定义不预开内存备用 `Document`（字节策略只存 `byte[]`），故该列为 `0/0`。

## 4. 读数说明与结论（基于上表第二轮实测中位数）

1. **无泄漏、无方案降级、预演零备份**：16 组全部满足 `standbysLeaked=0`（且备用打开计数非空、长轮零泄漏）、`tempFilesLeft=0`、预演备份 0 次；长轮 25 轮真实策略写入沉降后的堆/Old Gen 增量较大者介于 **0.09–0.16 MiB**（活文档本身多出的 25 轮×2 段内容增长属正常业务增量）。生产 `compiler-tools` 路径在 120/3000 段、4.33 MB 图片与修订批注样本上端到端全部通过。
2. **恢复时点成本对比**：失败后的换入/重开环节，`preopen-standby` 恢复中位仅 **0.02–0.03 ms**（直接接管已预开的备用树），而 `bytes-restore` 在失败时点才 `Docx.open` 字节，恢复中位为 **2.65–15.65 ms**（3000 段 `14.36 ms`，图片样本 `15.65 ms`）。把序列化+重开前移到写包前，换来故障时点恢复极快且确定性高，并避免“备用字节尚未验证能否打开就开始写业务”的风险。
3. **日常准备成本**：`preopen-standby` 的准备中位约为 `7.30 ms`（`text-120`）、`23.17 ms`（`text-3000` 序列化+预开；同一样本 `bytes-restore` 仅序列化为 `13.66 ms`）、`98.51 ms`（`images` 序列化+预开；`bytes-restore` 仅序列化为 `81.94 ms`）、`7.52 ms`（`tracked-comments`）。这是每条受保护正式 `edit`/`fill` 为批次隔离支付的固定代价。正常成功仍在原活树上执行，不换代、不丢无关 `RunRef`。
4. **故障总耗时读法**：三策略原型组的故障总耗时中位数主要成分是共有的严格 `Snapshot`/执行开销（如 `text-3000` 各组故障执行中位分别为 `93.75 / 101.93 / 82.49 ms`，其中包含对 3000 段构建 `Snapshot` 扫描的成本）加各自准备/恢复耗时；`preopen-standby` 故障总中位 `105.47 ms` 与 `in-place` 的 `93.75 ms` 差额远小于一次重开。`compiler-tools` 端到端还包含 `beforeExecute`、快照/引用清理、回执构造与成功路径的 10 项 `qualityPostCondition`（`text-3000` 成功端到端中位 `325.68 ms`）；回滚路径在换入后即返回 `batch_rolled_back`，不跑成功路径的写后质检 post-condition，因此 `compiler-tools` 故障列低于成功列属预期行为，不是计时错误。
5. **内存口径与限制**：表中 `成功/故障堆增量峰值` 为每轮前 GC 后约 2ms 采样 `MemoryMXBean` 观测到的相对峰值增量（可能漏短峰、受 GC 影响）；`进程峰值RSS` 是子进程自启动起累计 `VmHWM`（含 JVM、JIT、预热与全部短/长轮工作负载的高水位），本表最大值出现在 `text-3000 bytes-restore` 的 **592 MiB**（`preopen-standby` 对应行 RSS 分别为 `270.00 / 455.00 / 364.00 / 333.00 MiB`）。在 `-Xms256m -Xmx768m` 下 16 组均充足完成。结论：默认采用 `preopen-standby`；生产代码**不设**“文档太大就自动关保护”的开关。若部署环境内存极紧无法承担两棵 POI 树，应在容量规划/批前拒绝策略上显式处理或另批 PRD，而不是静默降级到 `in-place`。
6. **测量陷阱记录（探针测量口径改进，非产品 bug）**：
   - 首版探针曾用强引用 `IdentityHashMap` 集合追踪已关闭 `Document`，自身把已关闭 POI 树常驻钉住造成假堆增长；改弱引用 + 3 次 GC 沉降 + Old Gen 双核对后通过。
   - 首轮评审 P3-3 指出：`compiler-tools` 原先只 `release(current)` 关轮末会话当前树、未用 `onOpen` 追踪生产预开备用树（`standbysLeaked` 对该列近似空计数），且非工具策略 25 轮长轮里 `bytes-restore` 落入 `else` 分支只原地写而未做字节备份。本轮已通过 `setBatchRecoveryFactory` 接缝接入生产备用树追踪、`standbysOpened` 非空断言、`54/0` 实测计数与 `bytes-restore` 长轮真实字节备份修正，并按新读数完整重跑更新本报告。
7. **覆盖口径**：本轮探针耗时分布实测环境为 Linux + JDK `21.0.12.1` 子 JVM；JDK 11 运行时已通过全部生产与功能测试（977 项 `clean verify`），但未单独在 JDK 11 上跑本轮耗时分布探针。
