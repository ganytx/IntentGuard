# IntentGuard · 意图守卫

> **第二十届全国大学生软件创新大赛 · 赛题 2「AI 融入日常——面向移动终端的系统级智能体验创新」**
>
> 把被推荐算法劫持的注意力主权，温和地还给人。

## 核心理念与产品亮点

1. **温和摩擦（Gentle Friction），而非粗暴锁机**
   - 在 B 站首页推荐流实时读取可见视频卡片文本与坐标，对情绪对立、焦虑贩卖、猎奇标题党、营销号泔水及学习模式下偏离意图的内容覆盖 **macOS Light 暖瓷毛玻璃雾化层**。
   - **轻点**：弹性微缩 + 线性马达微振，并浮现 `误判放行` 快捷纠偏入口；
   - **原地长按 1.5s**：环形进度条推进完成“破雾”，把最终决定权留在理性大脑；
   - **滑动透传**：按在雾化卡片上直接滑动时，通过无障碍手势自动透传滚动，不卡手。

2. **注意力星图（Attention Constellation）**
   - 刷完一天手机不再空空如也：你在 B 站专注观看的高质量内容（及手动记录的阅读/自习）会沉淀进本地 SQLite **注意力数据库**，按七大知识域聚合成可双指缩放、拖拽、点开写 Apple Notes 式思考笔记的交互星图。
   - 严格遵守比赛“数据诚实”要求：首次体验提供内存级 **演示数据** 开关，绝不混入真实统计与导出报告。

3. **自带 API（BYO-API）+ 三级低延迟流水线**
   - 支持用户自行填入 **DeepSeek / 通义千问 / 豆包 / OpenAI / Gemini / 任意 OpenAI 兼容端点**（含本地 Ollama / vLLM），Key 通过 Android Keystore AES-256-GCM 加密存储。
   - `L0 用户纠偏/破雾白名单 (<1ms)` → `L1 内存 LRU & Room 缓存 (<5ms)` → `L2 本地快筛规则 (<10ms) + 云端大模型批量并发精判`。

4. **macOS Light / Apple Notes / Things 3 审美与手感**
   - 暖瓷底色 `#F6F6F3`、超细 hairline 分割线、物理弹簧开关与分段控制器、底部磨砂浮动 Dock、可贴边吸附的悬浮灵动胶囊。
   - 内置 **雾化手感体验沙盒**，无需开启系统权限即可立刻实测真实 AI 判定与长按破雾手感。

5. **预留未来演进架构**
   - `platform/PlatformCapabilities.kt`：解耦 `InferenceBackend`、`AmbientStatusSurface`、`ConstellationShareBridge`，后续迁移 **OPPO ColorOS**（端侧 AI / 流体云 / 超级碰一碰 / 互联开放能力）无需改动业务编排与 UI。
   - `video/SubtitleAnalyzerContract.kt`：预留 **一键省流 & 观点审视** 接口契约（公开 CC 字幕优先 → 可选 Cookie 解锁全量 AI 字幕 → 无障碍界面兜底）。

## 目录结构

```text
app/src/main/java/com/intentguard/app/
├── data/
│   ├── model/         # DomainModels (分类、预设、知识域、设置)
│   ├── db/            # Room 数据库 (attention_records / guard_events / calibration_rules / verdict_cache)
│   ├── prefs/         # KeystoreCrypto + DataStore SettingsRepository
│   └── demo/          # 内存级演示星图样例（绝不写入真实数据库）
├── engine/            # LocalRuleClassifier / OpenAiJsonParser / OpenAiCompatibleBackend / IntentDecisionPipeline
├── platform/          # 面向 OPPO ColorOS 迁移的平台抽象层
├── video/             # 预留「一键省流 & 观点审视」接口契约
├── service/           # BilibiliNodeParser / WatchSessionTracker / IntentAccessibilityService
├── overlay/           # Haptics / CardVeilOverlayView / FloatingPillView / OverlayManager
└── ui/
    ├── theme/         # macOS Light 暖瓷色板与排版系统
    ├── components/    # MacSurfaceCard / AppleSwitch / MacSegmentedControl / FloatingBottomDock
    ├── constellation/ # ConstellationEngine + ConstellationScreen（注意力星图）
    ├── guard/         # GuardScreen + FeedSandboxDialog（守卫控制台与体验沙盒）
    └── settings/      # SettingsAndLedgerScreen（API 配置、档案明细、验证报告导出）
```

## 编译与真机安装

### 构建 APK
```powershell
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
```
产物位置：`app\build\outputs\apk\debug\app-debug.apk`

### 安装到 Android 手机
- **方式一（直接拷贝）**：将 `app-debug.apk` 发送至手机并点击安装。
- **方式二（USB ADB）**：
  ```powershell
  adb install -r app\build\outputs\apk\debug\app-debug.apk
  ```

### 首次使用 3 步走
1. 打开 **意图守卫** → **守卫** 页，可先点 **试测雾化手感** 体验沙盒效果。
2. 点击 **去开启** 授权 **无障碍服务** 与 **悬浮窗权限**（建议在手机电池设置中将本应用设为“无限制/允许后台运行”，避免系统误杀）。
3. 在 **档案** 页选择模型预设（如 DeepSeek / 通义千问），填入你的 API Key 并点击 **测试连接** → **保存配置**。
   - 不填 Key 也可正常使用纯本地快筛规则模式。
   - 体验完成后，在 **档案 → 真实验证统计** 一键导出 Markdown 验证报告，直接用于大赛答辩材料。
