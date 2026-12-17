# 原版协议样板移植

原版协议的外壳由 schema 生成。五端的版本层分别编译，直接调用该版本的 Minecraft API。1.21.1 NeoForge 是重构样板，游戏内确认在阶段二。

## 代际差异

| Target | 原版接口差异 |
| --- | --- |
| 1.20.1 Forge | 物品与计划刻使用原版 NBT 保存。文字用 Component.Serializer。命令回调带 Brigadier 上下文，朗读列表的行位置由原生方法访问 |
| 1.21.1 NeoForge | ItemStack 与 Component 使用 Codec，实体使用原生 NBT 保存。命令使用 CommandSourceStack 的数值权限与 CommandResultCallback |
| 26.1.2 NeoForge | RegistryAccess 改用 lookup，标识为 Identifier，实体保存用 TagValueOutput。计划刻与 Brain 使用原版打包 Codec。命令使用 PermissionSet，GUI 用 KeyEvent 和 GuiGraphicsExtractor |
| 26.3 NeoForge | Screen、HUD 和 Overlay 从 GUI 对象分别取得，朗读输出带 NarrationTrigger。输入键分类、原版时钟和进度更新回调按该代接口接入 |
| 26.3 Fabric | 与同代原版格式一致。客户端朗读与玩家技能位于 client 源码集，按键与容器偏移使用既有客户端访问器 |

## 原版名称对照

下表用于跨版本核对，读取仍返回运行版本的注册 ID 和实际文字。语言文件可能保留旧键，不能据此判断旧注册 ID 仍存在。

| 1.20.1 | 1.21.1 及后续 Target | 原版翻译键 |
| --- | --- | --- |
| minecraft:grass | minecraft:short_grass | block.minecraft.grass → block.minecraft.short_grass |
| minecraft:scute | minecraft:turtle_scute | item.minecraft.scute → item.minecraft.turtle_scute |

## 验证

编译通过表示 Java 接线与当前依赖签名匹配。控件真正滚动、朗读焦点、物品原生载荷、命令反馈和步行结果按[阶段二清单](testing-refactor.md)验证。
