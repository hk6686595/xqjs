# 安卓端助手（Kotlin）

在手机上独立运行：`MediaProjection` 抓天天象棋画面 → 本地识别 → 皮卡鱼算招 →
悬浮层画箭头。不依赖电脑，也不注入游戏进程。

## 目录

```
android/
├── app/src/main/java/com/xq/assist/
│   ├── core/      规则内核（Pieces/Board/Rules/Fen/Iccs/Notation）
│   ├── capture/   定标 + 整盘识别（Recognizer/TemplateSet/PieceNet/GlyphOcr/CalibrationPicker）
│   ├── engine/    皮卡鱼 UCI 客户端、权重下载、分析设置
│   ├── service/   MediaProjection 抓屏服务
│   ├── overlay/   悬浮层（HintView + OverlayService）
│   └── ui/        主界面 / 定标 / 识别回归自测
├── app/src/main/assets/
│   ├── templates/       175 张棋子模板（与 PC 版同一套）
│   ├── piece_mlp.bin    兵种分类 MLP（由 PC 端 piece_mlp.npz 转换）
│   ├── pieces_wood/     棋子图（悬浮层备用）
│   └── board/           木纹棋盘图
├── app/src/debug/assets/shots/   8 张实机截图（仅 debug 包）
├── tools/npz_to_bin.py            PC 模型 → 安卓资产的一次性转换脚本
└── app/src/main/jniLibs/         引擎二进制（不入库，见下）
```

识别是三票融合：**MLP 兵种分类 + 整图 NCC + 笔画 OCR**，且采用 PC 端的
**概率分布融合**而不是「各证据 top1 置信度相加」。MLP 只负责
「帅/仕/相/马/车/炮/兵」，红黑仍由字色决定；模型缺失或损坏时自动回退到
原来的 NCC + OCR。定标对齐质量用不含 MLP 的 NCC/OCR 置信度判断，避免
MLP 在半对齐网格上过度自信。

> **为什么要用概率分布融合**：`GlyphOCR` 的字形字典和 `TemplateSet` 是同一批
> 模板学出来的，两条证据高度相关、并不独立。旧版把三条证据的 top1 相加，
> 等于让同源的 NCC+OCR 以两票压过 NN 一票。实测（8 页 × 偏移 0/1/2/3px，
> 700 个有子格）兵种准确率：NN 单独 0.9429、旧「置信度相加」0.9029、
> 概率融合 0.9443 —— 旧做法的融合反而把 NN 拖低了 4 个百分点，
> 「黑象读成马」就是这么来的。
>
> 另外还有一条**结构性仲裁**：每方最多 2 马 2 象、象只能站在 7 个固定点。
> 若某方出现 3 匹马且象不足 2 只，必有一匹其实是象，自动改回；反之象落在
> 非法点或超过 2 只，也不会被静默丢弃，而是改判为马。这条规则在 8 张实机
> 截图上零误伤（已验证不触碰任何正确棋子）。
>
> **红黑阵营改成整盘自适应**：字色判红黑过去用单一全局阈值，但实测不同页面
> 差别极大——残局页黑棋 redness 在 -0.8..-1.0，真实对局页只有 -0.11..-0.52。
> 固定阈值 0.12 会把对局页的黑士（-0.112）判成「颜色不明确」，兵种默认按
> 红方处理，于是整盘「兵种对、阵营反」。现在先收集整盘所有棋子的字色，
> 用一维二分聚类找这一盘自己的红黑分界（两簇太近/样本太少/一侧占比过低时
> 回退固定阈值 0.05）。实测（8 页 × 偏移 0/1/2/3px）整盘逐格全对从
> 20/32 提升到 25/32，0px 基线从 6/8 提升到 **8/8**，阵营错误归零。

## 支持的游戏

主界面「识别」按钮切换识别目标，各自用一套独立的棋子模板：

| 游戏 | 包名 | 模板目录 | 状态 |
|---|---|---|---|
| 天天象棋 | `com.tencent.tmgp.chess` | `assets/templates` | 已内置 175 张样本 |
| JJ 象棋 | `cn.jj.chess` | `assets/templates_jj` | **待切模板** |

两套模板不能混用：字形、描边、棋子底色、立体感完全不同，硬套只会读出
一盘错子。所以切到某个游戏但它的模板还没就位时，「识别」按钮会显示
「缺模板」，点「分」也会明确拒绝而不是给出错误局面。

### JJ 象棋：从实机截图切模板

JJ 象棋的 APK（Unity 2022.3）里棋子是图集纹理 + 3D prefab，不是渲染好的单颗
棋子图；直接导出的美术资源与屏幕上的实际样子（缩放、描边、叠字）对不上。
所以和天天象棋一样，**从实机截图切模板**：

```powershell
# 1) 在 JJ 象棋里截一张开局/对局画面，存成 jj-opening.png
# 2) 先核对定标（打印每格像素，确认网格对齐）
pwsh -c "python tools\make_templates.py --shot jj-opening.png --corners 67,330,831,1190 --grid"

# 3) 切模板并写入 assets/templates_jj
python tools\make_templates.py --shot jj-opening.png --corners 67,330,831,1190 `
    --label "0,0=br;1,0=bh;2,0=be;3,0=ba;4,0=bk;5,0=ba;6,0=be;7,0=bh;8,0=br;..." `
    --build --dir templates_jj
```

`--dir` 相对于 `安卓端/app/src/main/assets/`。需要覆盖多个页面（残局/对局/
不同皮肤）时用 `--append` 追加样本，编号会自动接在已有样本之后。

> 标注格式与天天象棋完全一致：`x,y=棋子码`，棋子码见 `Pieces.code()`
> （`rk/rr/rc/rh/re/ra/rp` 红方，`bk/br/bc/bh/be/ba/bp` 黑方）。

## 前置

- JDK 17+（已在 JDK 21 上验证）
- Android SDK（platform 36 / build-tools 36）
- NDK r27+（用于编译皮卡鱼）
- **Gradle 9.3.1**（AGP 9.1 的最低要求；PATH 里的 8.x 会直接报版本错误）
- `sdk.dir` 写在 `android/local.properties`

> 如果机器上装的是旧 Gradle，用 Android Studio 自带的 Gradle，或直接调用
> `~/.gradle/wrapper/dists/gradle-9.3.1-all/*/gradle-9.3.1/bin/gradle.bat`。

## 编译引擎（只需做一次）

```powershell
# 1) 拉源码
curl -L -o pikafish-src.zip https://codeload.github.com/official-pikafish/Pikafish/zip/refs/heads/master
Expand-Archive pikafish-src.zip -DestinationPath .

# 2) 让 NDK 的交叉编译器进 PATH（Git 的 sh 用来执行 Makefile 里的 POSIX 命令）
$ndk = "$env:ANDROID_HOME\ndk\<版本>\toolchains\llvm\prebuilt\windows-x86_64\bin"
$env:PATH = "$ndk;C:\Program Files\Git\usr\bin;C:\Dev\mingw64\bin;" + $env:PATH

cd Pikafish-master\src
mingw32-make -j8 build ARCH=armv8  COMP=ndk   # 得到 pikafish（arm64）
Copy-Item pikafish ../../android/app/src/main/jniLibs/arm64-v8a/libpikafish.so

Get-ChildItem *.o | Remove-Item -Force
mingw32-make -j8 build ARCH=x86-64 COMP=ndk   # 模拟器用（x86_64）
Copy-Item pikafish ../../android/app/src/main/jniLibs/x86_64/libpikafish.so
```

> 注意：AGP 会给 .so 做 strip，产物变小但功能不变；`jniLibs` 里的文件按
> `libpikafish.so` 命名，运行时从 `applicationInfo.nativeLibraryDir` 直接 exec。
> 因此 `build.gradle.kts` 里开了 `useLegacyPackaging = true`，
> Manifest 里也有 `android:extractNativeLibs="true"`。

## 打包

```powershell
cd android
gradle :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

### 更新兵种模型

PC 端重新训练 `piece_mlp.npz` 后，转成安卓资产即可（只依赖 numpy）：

```powershell
python tools\npz_to_bin.py
# 默认读 ../PC端/xq/assets/piece_mlp.npz，写 app/src/main/assets/piece_mlp.bin
```

## 首次使用

1. 安装 APK，授予通知权限。
2. 主界面「开始抓屏」→ 允许录屏。
3. 打开天天象棋的对局/残局页；
4. 回助手点「定标」→ 显示当前画面 → 依次点棋盘**左上角**和**右下角**的交叉点 → 保存。
5. 点「悬浮提示」→ 允许「显示在其他应用上层」；屏幕右侧出现圆形「分」按钮（可拖动），
   旁边（左侧）有一个小圆片 `红 / 黑 / 自`，点按循环切换「轮走方」（自动 → 红 → 黑），
   两个按钮并排、一起拖动。
6. 轮到自己走时点「分」：助手会隐藏悬浮层 → 抓帧 → 稳定检测 → 识别 →
   引擎分析。**右上角**结果卡会显示评分、最佳着法、深度/节点、视角与轮走依据
   （放右上角是为了不挡左上角的玩家头像/昵称），
   棋盘上画出粗青箭头（第 1 步）、细箭头（后续 PV）和序号。
   每颗识别出的棋子右下角会显示两行小标签：**上行中文棋名、下行置信度**
   （如「车 / 98%」）。低置信标签转橙色，红黑按阵营着色；和 PC 端截图标注一致。
   搜索过程中结果卡实时显示「思考中… 深度 N · 评分 · 当前着法」。
   **分析中再点「分」= 取消**。
7. 主界面新增设置行：
   - `快 0.6s / 标准 1s / 深 2s`：思考时间；
   - `线程自动 / 2 / 4`、`Hash 32/64/128`：引擎资源（改动后下次分析自动重启引擎）；
   - `我执 自动/红/黑`：玩家执子方；`轮走 自动/红/黑`：强制轮走方；
   - `标注 开/关`：是否显示棋子右下角的棋名+置信度（默认开）；
   - `诊断帧 开/关`：是否保存 `last-analysis.png`（默认关，文本诊断始终保存）。
8. 箭头位置差几像素时：**长按「分」**进入微调模式——网格直接叠在真实游戏画面上，
   单指拖动平移、双指缩放，对齐棋盘后点「存」保存；**长按「存」取消**并恢复原网格。
   （定标页只能拿到打开定标时的那一帧，真实对局页若有分析条/状态栏差异，
   网格会差十几像素，用这个在实机上对齐。）
9. 权重（约 48MB）首次需点「下载权重」，存放在
   `/sdcard/Android/data/com.xq.assist/files/pikafish.nnue`；也可用 adb 手动推。
   悬浮层开启时会在后台预热模板与引擎，首次点「分」不再等 1–3 秒加载权重。

## 识别自测

主界面「识别自测」会用 `src/debug/assets/shots/` 的 8 张实机截图逐格对拍。
加入 MLP 三票投票后为 **8/8 全部逐格正确**（此前模板 + OCR 为 7/8，
`start_black.png` 的 (2,7) 会读错）。页面会打印每例耗时、是否翻转、
对齐平均置信度与轮走方；末尾还会跑一次「开局页故意偏 (12,8)px」的精修回归。

页面还会用 175 张模板图直接跑 MLP 自检：正常应 >90%（实测 164/175），
如果接近随机水平 1/7，说明 `piece_mlp.bin` 转换有误。
若模型缺失/损坏，页面会显示「NN=未启用（回退模板）」，结果可能回到 7/8，
但不会影响使用。

## 已知限制 / 风险

- **手动触发**：点「分」才分析，不做常驻自动识别（省电、也不那么容易被感知）。
- **悬浮层会被 MediaProjection 录进去**：抓帧前必须把悬浮窗从 WindowManager
  移除，抓完再加回（已实现；只设 INVISIBLE 不够）。
- **静态画面不产帧**：MediaProjection 只在画面变化时出帧，所以服务里缓存
  最近一帧（200ms 节流），`captureFrame()` 返回缓存拷贝。
- **定标会自动微调**：流程与 PC 端一致——先对输入定标做四边快速抛光
  （14×14，最便宜），不够再 ±32px 粗搜 + 抛光，最后从当前最佳做 ±6px、
  最多 24 个候选的全分辨率细搜；全程有超时/取消。判据是「局面合法 +
  对齐平均置信度 ≥0.97 + 无低置信格」，达标后继续爬到 0.99。
  **对齐置信度不含 MLP**：MLP 在半对齐网格上仍可能很自信。
  定标页有「取消微调」按钮；悬浮层自动精修默认上限 8 秒。
  **精修未达标时不会改网格**（会收敛到「整体错一行」的候选，棋子还在但都标错行，
  应用后红帅/黑将消失，表现成「红方死局」）。
- **多份定标择优**：同一分辨率可以保存多份（残局页/对局页棋盘位置不同）。
  分析时会逐份识别打分，选棋子数、对齐置信度、低置信比例综合最好的一份；
  没有可用候选才自动精修，精修成功才保存，失败会提示重新定标。
- **视角与轮走方**：优先按将/帅相对上下判断截图是否翻转（残局子少时也稳），
  不再依赖「上半场红子 ≥5」。玩家执黑/轮走方可在主界面或悬浮层圆片手动覆盖，
  结果卡会显示「红方视角/黑方视角」和判断依据。
- **悬浮层可现场微调**：长按「分」→ 网格叠在真实画面上，拖动/双指缩放对齐，
  点「存」保存；长按「存」取消。这是解决「定标帧与对局页布局差十几像素」的最终手段。
- **诊断**：`last-analysis.txt` 每次分析都会写（含 FEN、轮走依据、对齐均值、
  设置）。整屏 PNG 默认不写，避免每次分析多几百毫秒；需要现场时打开「诊断帧」。
- **FLAG_SECURE**：若游戏对局页禁止截屏，MediaProjection 会黑屏，整个方案失效
  （PC 版的 `adb screencap` 能抓到画面，说明该页面目前没有此标志）。
- **账号风险**：实时悬浮提示属于对局辅助，可能违反游戏用户协议；游戏也可能
  检测悬浮窗。本项目只做显示，不自动走子。
- **分发**：这类应用不适合上架 Google Play，建议侧载。
- 引擎为 GPL-3.0，随包保留 `Copying.txt` / `NNUE-License.md` 并公开源码。
