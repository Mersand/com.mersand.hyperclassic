# 材质跟随问题清单（待子代理研究后逐项修复）

日期：2026-12-04
状态：官方材质切换链路已通（ModuleMain 读 Secure.material_style，磨砂=0 不装玻璃 hook）

## 主人实测（磨砂模式下）

| 元素 | 状态 | 分析 |
|---|---|---|
| 通知卡片 | ✅ 已跟随（变磨砂） | L4/L4b/L14 正确跳过玻璃化 |
| **通知文字** | ❌ 仍是固定亮白 | 玻璃态文字白强制 hook（L24/L25/L30/L33）未随 wantGlass 关闭 |
| **QS 磁贴** | ❌ 不受影响（仍玻璃态） | L19/L21 的 qs_material/tile_material hook 不检查 material_style |
| **亮度条** | ❌ 不受影响 | L26/L28 slider hook 同样不检查 |

## 修复方向（等研究报告确认后实施）

1. **文字白**：ModuleMain 的 wantGlass=false 时，L24/L25/L30/L33 的 enableGlass 参数
   已经是 wantGlass 了吗？查 install(module, cl, enableGlass) 的传参链。
   实测说明这些 hook 没有走 enableGlass 门控，或门控变量是另一份。

2. **QS 磁贴 / 亮度条**：L21 applyTileGlass 和 L26/L28 slider hook 完全没接 enableGlass，
   由 debug.hyperclassic.tile_material / qs_material prop 独立控制。
   修法：这些 hook 点在入口加「材质跟随检查」——
   wantGlass=false（官方磨砂）时直接跳过玻璃化。

3. **注：** lite 自绘材质方案已撤销，LiteMaterial.java 保留待参考。
   现在的方向是「官方磨砂 + 模块只补边缘高光描边」。

## 关联
- 子代理1 blur-style-research：官方 Blur vs Glass 逐 API 对照
- 子代理2 edge-glow-research：边缘高光描边方案对比
- 报告落点：docs/RESEARCH_20261204_BLUR_VS_GLASS.md、docs/RESEARCH_20261204_EDGE_GLOW.md
