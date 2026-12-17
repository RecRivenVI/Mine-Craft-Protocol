# UI 与世界首个里程碑状态

UI、世界与完整Showcase均 **IN PROGRESS**，尚未READY。NeoForge 1.21.1 代表端合作验收已执行，完整五端人工接受尚未成立。
[产品导览](overview-mine_craft_protocol.md)先解释完整产品、实际用法、已实现与研究边界；本页继续负责具体状态。
Developer Preview基线4346328d已完成自动冻结与Alpha分发；其五端UI/世界、45秒连续正确性、单JAR及服务端/三安装组合证明仍保留，不等于人工接受。
五端本地化与本候选自动冻结已完成，NeoForge1.21.1七包原生配置合作验收通过。下方双里程碑矩阵保留DP基线，不把这项配置验收当作完整领域人工接受。实际分发身份以外置latest及快照清单为准，不用新build文件替换旧快照。
恢复先读本页及[执行计划](plan-execution.md)，普通开发直接与用户协作；不自动恢复旧Goal或扩展其他批次。
既有自动冻结依据见[自动收尾记录](phase-1-core_delivery.md#2026-10-31开发者预览自动冻结)，安装和发布历史见[交付记录](phase-1-core_delivery.md#2026-10-22-e世界单jar与alpha交付)。

## 当前工作与下三步

当前交付为 `20261102-0651-ad6a7b13`，源码提交 `3d5c1e6324d788d4f35baf4e2f94e08a3f1b7b20`。冻结 JAR、清单、手册和 120 份既有证明保持各自的原始绑定。

NeoForge 1.21.1 代表端合作验收使用同批源码客户端和冻结 JAR 的独立产品服。用户验证了非接管协作、聊天草稿保留、普通接管与扩展拖拽中的物理 Esc、明确同意后重新接管，以及 Modern UI 的中文输入法提交。Agent 另行核对了撤权与恢复、双端委托、界面和工作台、服务器录制，以及 EMI、AE2、CC、Exposure、Create 与 LittleTiles 的代表流程，系统录像和运行回执保留于仓外证据批次 `CooperativeAcceptance/20261112-145150-full`。LittleTiles 的开门已确认，运动结构的再次选中和关门未闭环。Debug Arm 驱动的连续扩展采样及撤销未执行。

1. 代表端合作验收检查点已推送为 df159cfb。
2. 重构本批静态实现已通过五端检查。自绘控件、普通远端反馈与七包效果需要真实运行，详见[重构账本](ledger-refactor.md)。
3. 阶段二回归三个已知问题：LittleTiles 的同步预算隔离发生在蓝图写入之后，Modern UI 退出时向已关闭的 UI 线程提交清理，以及 Exposure 的原生照片查看命令因未分类而在发送前被拒。

## 双里程碑五端矩阵

P=仍有必需实现/覆盖，V=本包有限自动验收已具备、共同交付/真人可能仍待，均非领域READY。
剩余数按交付验收组计数，共5组，均需集中真人合作/体验；不是缺陷数、测试数或百分比。
主体实现、消费者整合与当前候选自动冻结已闭合；完整领域仍需用户接受，不把自动通过写成真人通过。

| 工作包 | Forge 1.20.1 | NeoForge 1.21.1 | NeoForge 26.1.2 | NeoForge 26.3 | Fabric 26.3 | 剩余组 | 粗估工作量 | 完成条件与最近证据 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M-01 分类/权限 | P | P | P | P | P | 2 | 集中真人验收 | 01c/d/e/h/i/j自动组已具备；01f/g的真人撤销、非接管并行体验仍待，不借脚本OP或Agent Esc代替 |
| M-02 UI USER | V | V | V | V | V | 0 | 自动闭合 | 02a～g五端有限all；外部服务、缺类、管理发送前拒绝边界明确 |
| M-03 UI DEBUG | V | V | V | V | V | 0 | 自动闭合 | 03c含建议/旁观/本地typed、MCP与网页隔离五端整组通过 |
| M-04 HUD/Toast | V | V | V | V | V | 0 | 自动闭合 | H-02～10适用native draw/生命周期及Demo；不外推最终像素/网络/第三方 |
| M-05 世界 USER | V | V | V | V | V | 0 | 自动专项闭合 | 05a～h五端专项齐备；05g当前命令/生命周期通过，最终受影响冻结计M-10 |
| M-06 世界 DEBUG | V | V | V | V | V | 0 | 自动闭合 | 06a～h既有集成服批准目录五端专项闭合，含CF-022；06i版本链保留；新部署收口计M-09 |
| M-07 命令 | V | V | V | V | V | 1 | 1～3小时 | 07d五端自动权限变化各6项；剩真人协作、普通服务器权限变化与Esc |
| M-08 固定副本 | V | V | V | V | V | 0 | 自动组闭合 | 客户端与服务器不可变副本/事实哈希、锁、主体夹具；不复制Runtime凭据，不覆盖未知目录 |
| M-09 三部署/Peer | V | V | V | V | V | 0 | 适用自动组闭合 | 当前五端单JAR服务端/三组合重跑通过，含嵌套MCP条件、无Peer/委托本地UI发现及控制台类别；不外推全部边界或真人体验 |
| M-10 回归/制品 | V | V | V | V | V | 0 | 自动冻结闭合 | 完整检查、五端既有UI/世界组、45秒持续移动/观察/强停止、Core展示及最终单JAR安装通过；性能未测，历史NOT_MET保留 |
| M-11 展示 | P | P | P | P | P | 2 | 用户集中体验 | 保留客户端17项基础，增加服务器/委托展示入口；完整合作展示与现场体验尚未执行 |
| M-12 交付 | V | V | V | V | V | 0 | 分发候选可用 | 同批JAR/清单/手册门禁具备，实际提交和固定批次以Git/latest记录为准；所有旧快照保留，不代表人工接受 |

推进顺序：M-02/03/04自动组和既有M-05/M-06专项保留；当前M-09初始控制台与首批主世界DEBUG已闭合。
后续按用户安排集中M-01/M-07真人协作与M-11体验；自动冻结和分发不消除这5组待验，不自动恢复旧Goal。
四项静态审查发现已收口；完整里程碑仍待上述接受步骤，不依据既有测试数量推算READY日期。

## 世界组完成口径

分支见[世界目录](../design/concept-world_control.md#完整操作覆盖目录)，USER Act不由DEBUG代替。

| 组 | 必需范围 | 当前 |
| --- | --- | --- |
| 05a | WU-01～04：移动/攀爬/流体/相机及持续输入 | 五端专项闭合；含改键/原版平滑与强停止、退出重入清理 |
| 05b | WU-05/15/16：特殊移动/载具/滑翔 | 五端专项闭合；含真实双玩家驾驶/乘客 |
| 05c | WU-06/07/08/10：物品/破坏/放置/工具，含无效果诚实回执 | 五端item-utility、placement-branches、world-placement-receipts和full当前冻结通过 |
| 05d | WU-09/19：世界方块与UI桥接 | 桥接/书架/交互站、锚/真实重生五端冻结回归通过；26.1.2单次灯熄灭未复现项保留 |
| 05e | WU-11/12/13：战斗/蓄力/消耗/投掷 | combat-use/range-branches/world-seats/full五端当前冻结通过；不测性能或外推动态Boss |
| 05f | WU-14/17：实体/拾取/自然反馈，客户端掉落物ID/数量 | entity-branches/entity-social/entity-parts/full五端当前冻结通过；保留Loader原生消耗差异，不外推动态Boss |
| 05g | WU-18/20：生命周期/维度/重生/原生命令 | 五端lifecycle、player-command、command-configuration、command-collaboration及input-context当前回归通过；真人另计 |
| 05h | 缓存区域/section分页，范围/年龄/预算/续读，不自动寻路 | 五端功能闭合：实际页/点查、预算/半径、单用/取消/闲置到期；未重测性能 |
| 06a | WD-01/04：玩家/实体字段与合法typed状态 | 五端闭合：批准状态/属性/效果/装备/AI标志及权限负控；定位/关系另计 |
| 06b | WD-02/06：库存/装备/方块实体，含CF-022分页 | 五端闭合：原生物品/名字/损坏值、分页序列化、pending loot拒绝；其余业务字段只读 |
| 06c | WD-03：实体生命周期 | 五端闭合：原生工厂/discard、成员版本、旧身份拒绝、非加载与MCP清理 |
| 06d | WD-07：环境 | 五端闭合：原生时间/天气/规则、控制版本与自然推进、拒绝/恢复及MCP；播放只读 |
| 06e | WD-08：关系 | 五端闭合：原生骑乘/牵引/归属、参与者版本、双授权、MCP及副作用恢复 |
| 06f | WD-09/10：有界batch/只读模拟/已加载区域 | 五端闭合：调度预算、原生传播防加载及部分效果/MCP/录制回执；非回滚 |
| 06g | WD-11：合法LIVE转移 | 五端闭合：原生定位/换维度、精确身份读取、非加载/版本/Arm拒绝、MCP与恢复 |
| 06h | WD-12：Provider/Fixture批准目录 | 五端闭合：真实schema/policy声明、独立权限、版本/批次、MCP及Fixture污染分离 |

## 当前可复制快照

当前固定批次为20261102-0651-ad6a7b13，实际分发位置从既有latest.txt选择一次；本机路径见仓外Organization说明。
本体、扩展与Companion的文件身份及证明以快照alpha-manifest.json为权威，手册为AGENT_GUIDE.md；按固定分发工作流复制和保留。
其他线程登记使用后复制固定目录，不直接引用build/，不以HEAD单独判断候选或混用手册/JAR。

既有Developer Preview自动冻结采用profile=e_world_trial_v1，并以developerPreviewFreeze补充具名冻结证明；当前扩展批次采用extension_platform_trial_v1。两者的证明范围与绑定身份分开保留，humanAcceptance=NOT_PERFORMED、fullMilestonesComplete=false继续按完整里程碑解释，不抹去专门配置合作验收。
五端仅Loader和一个发行JAR的全新安装进入世界、握手/USER读取及保存退出/关闭通过；不是制品全部功能或真人验收。
已修CF-017/018/072、071、021、019、023，使用方组合仍待复测；详细来源见[阶段记录](phase-1-core_delivery.md#2026-10-20-e-ui参考端增量验证)。

开放项：SDL3启动、26.1.2 HUD写文件/TLS下载/灯熄灭，以及1.21.1 UI优化器取消的历史单次异常原记录。
本轮另修复并验证优化器自然完成后的Consumer竞争判定，不据此认定历史未知异常同源；当前矩阵未复现的记录不删。
复测通过不等于修复，根因未定项及原失败保留在阶段索引；Runner保留原始错误。
历史三攻击比值仍NOT_MET，本批不测性能、不删hold/冷却/GUI节奏凑指标。
原生消费不等于伤害，CLIENT_KNOWN预测不等于服务器确认；取消、held=0、无迟到及权限/截图隔离不放宽。

## 合同与限制

- READ只读；OPERATE不接管键鼠，获准原生命令/DEBUG可与真人并行；TAKEOVER持既有Lease。
  USER/DEBUG独立读取授权，模式不授予scope/Arm；Esc仅撤销接管并持续要求重新同意，合法独立DEBUG由模型结合用户决定。
- UI USER只读实际呈现；世界USER为有界客户端缓存，不自动加载Chunk、读存档或开放服务器内部数据。
  PLAYTEST、FIXTURE、DEBUG_PRIVILEGED不混淆，Operator UI不进入默认截图/录制。
- mod_client_side=optional、mod_server_side=optional，两端均可单独安装；M-09独立Runtime/初始控制台已五端验证，有限Peer仍依赖在线ServerPlayer。
  命令统一USER，原生可见性不代表授权或执行成功，不提升主体。
- 第三方Sodium/自绘UI存在语义缺口，授权后可截图/坐标回退；不宣称自动适配。模板/Target/依赖固定，不开展整合包测试。
- 自动测试1920×1080静音、4GiB、一次一个自有客户端；禁止Computer-Use/宿主输入注入/操作用户Prism或重要存档。
  不实施Persistent Write、后续Phase、E1/E2/E3、Fake Player、第二界面或寻路。

## 使用方反馈分诊

19条：接收11（缺陷5/缺口6）、待信息1、范围外7；未直接归为调用方/环境。
来源见[阶段分诊](phase-1-core_delivery.md#2026-10-20接收反馈分诊与后台相机最小复现)，使用方组合待复测。

| 归位 | 编号 | 当前结论 |
| --- | --- | --- |
| 已交付，等复测 | CF-017/018/072、071、021、019、023 | 修前/修后与受影响五端证明见上一批阶段索引 |
| 已交付，等复测 | CF-022 | 有界分页、五端Native/真实MCP专项及单JAR安装通过，已随本批E世界Alpha交付 |
| 第三方后续 | CF-015、064、056 | RRO/Modern UI语义及渲染阶段组合，范围外 |
| 待补信息 | CF-024 | 缺同批Target/玩家权限/discover与suggest原始回执 |
| 不在本批 | CF-016、025、063、065～068 | 不支持Target/受限tick/扩展平台与宿主工具 |

CF-056初判Radiance移植渲染阶段适配为主、双方协作：末帧Operator UI与私有GUI scope不匹配。
不转发线程，不关闭Chrome或截图隔离绕过，本项目原版修复不证明该组合修复。

## 验证入口与集中人工清单

[世界验证](../../validations/conformance-world_read/validation.md)、[UI验证](../../validations/conformance-vanilla_ui/validation.md)与
[发行验证](../../validations/regression-v1_release/validation.md)按实际依赖核验。
[固定快照工作流](../development/workflow-alpha_agent.md#固定分发与使用登记)负责分发；不自动运行全套Showcase或人工验收。

代表端结果按本页上方记录，其余 Target 的真人体验仍待验证。步骤和证据口径见[集中合作验收清单](../development/testing-cooperative_acceptance.md)。
