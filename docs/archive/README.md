# 归档文档索引（只读）

> 更新：2026-12-14。这里的文件**不再维护**，只作为当时的决策与证据存证。
> 当前状态请回 [`../README.md`](../README.md) 的入口与主题表。

| 文档 | 日期 | 内容 | 为什么归档 | 当前替代 |
| --- | --- | --- | --- | --- |
| [`handover-jvmti-native-2026-12-11.md`](handover-jvmti-native-2026-12-11.md) | 2026-12-11 | 2.3.30 的 JVMTI/native 交接快照（三件套、E0–E6、A1–A3 路线） | 已被 2.6.3 交接取代；2.4–2.6 新增 dispatch、第三档、拦截面、控制面不在其中 | [`../handover-2.6.3.md`](../handover-2.6.3.md)、[`../jvmti-native.md`](../jvmti-native.md) |
| [`handover-jvmti-native-full-2026-12-09.md`](handover-jvmti-native-full-2026-12-09.md) | 2026-12-09 | JVMTI/native 逐轮执行全文（M0–M5、E0/E2''、E6、评审与路线草稿） | 正文已提炼进当时的交接入口 | [`../handover-2.6.3.md`](../handover-2.6.3.md)、[`handover-jvmti-native-2026-12-11.md`](handover-jvmti-native-2026-12-11.md) |
| [`handover-2026-12-07.md`](handover-2026-12-07.md) | 2026-12-07 | 2.3.21→2.3.28 的断根/移除 + 客户端界面交接快照 | 其“下一轮复测”已被 2.3.29/2.3.30 取代 | [`../defense-worklog.md`](../defense-worklog.md) §10.5/§17–§19、[`../attack-handover.md`](../attack-handover.md) |
| [`handover-2026-12-08-jvmti-native.md`](handover-2026-12-08-jvmti-native.md) | 2026-12-08 | 旧路径存根（§8.x / §13.x 的章节映射） | 只作旧引用兼容 | [`handover-jvmti-native-2026-12-11.md`](handover-jvmti-native-2026-12-11.md)、本目录全文 |
| [`review-2026-12-09-next-stage-plan.md`](review-2026-12-09-next-stage-plan.md) | 2026-12-09 | 对 M-A~M-E 计划的评审与路线重排（含当时中间产物数字） | 计划已落地（Phase 0/1/2/4 完成，2.3.30 发布），数字为中间快照 | [`handover-jvmti-native-2026-12-11.md`](handover-jvmti-native-2026-12-11.md) §9 |
| [`borrowed-from-stardome-editor-2026-12-06.md`](borrowed-from-stardome-editor-2026-12-06.md) | 2026-12-06 | 从隔壁编辑器借鉴/不借鉴的 13+8 条取舍 | 其中“本项目不做 JVMTI”已被推翻；开关数 6→35 | [`handover-jvmti-native-2026-12-11.md`](handover-jvmti-native-2026-12-11.md)、[`../mechanic-panel.md`](../mechanic-panel.md) |

## 归档约定

- 文件名保留日期：`<kind>-<date>.md`；迁移后不再改名。
- 文首必须有「已归档 + 日期 + 当前替代文档」三行，正文里的失效路径就地修正（如 `build/libs/*.jar` → `dist/*.jar`）。
- 不要修改归档文件的结论去“追平”当前版本；需要新结论时写进当前文档。
