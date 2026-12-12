# Android 搜索提速策略与验收

**先优化首条可用结果，再看整轮收尾。** 全局搜索跨多个独立来源，单个服务器的响应时间不由客户端控制。首条可用不是第一个空响应，也不是把显示上限改小。

- **手机／平板：** HTTP、Emby、Alist 与脚本插件继续分池。HTTP 任务按实际可执行容量派发；低内存预算下，在有等待且可运行的插件时预留一个名额。避免 HTTP 队列占完共享名额，不提高总并发或请求数，不改搜索暂停、取消或详情返回逻辑。
- **电视：** 在同一配置、隐私模式和引擎代内，用短时记录调整已有队列。近期有效命中最多获得 180ms 的优先加权，明显更快的其他来源仍可先跑。用户指定的来源仍排第一，未知、空结果和慢来源不被剔除；记录 5 分钟到期，不保存搜索词。
- **同类产品参考：** [NewPipe 的搜索实现](https://github.com/TeamNewPipe/NewPipe/blob/dev/app/src/main/java/org/schabi/newpipe/fragments/list/search/SearchFragment.java#L834-L848) 分开首批请求与后续翻页，新搜索取消旧任务；MarcoMovie 保留按来源陆续显示和详情返回语义，不照搬单服务模型。[Kodi 的接口说明](https://github.com/xbmc/xbmc/blob/Omega/xbmc/interfaces/json-rpc/schema/methods.json#L1481-L1510) 区分返回条数与提供方的检索耗时；不把减少卡片数当网络加速。下一步先拆分排队、来源响应、UI 首次绘制三段；仅当重复查询确实占比高且隔离可验证，再评估短时缓存命中优先，不做后台预搜或盲目加线程。

## 离线基准

基线 `39ab753` 对比候选 `154fe70`；用真实调度器、相同合成来源和耗时，每组 4 轮预热、40 轮计时。峰值并发前后相同；各来源各完成一次。单位 ms，单元格为 **p50 / p95**。

| 场景 | 来源／并发峰值 | 首条有效回调：前 → 后 | 全部回调：前 → 后 |
|---|---|---|---|
| 手机，插件命中 | 32 HTTP + 6 插件／22 | 56.94 / 63.10 → 21.05 / 25.50 | 94.54 / 101.12 → 73.74 / 83.70 |
| 手机，HTTP 命中 | 32 HTTP + 6 插件／22 | 35.35 / 37.07 → 35.38 / 36.67 | 93.95 / 98.93 → 72.80 / 82.25 |
| 手机，小内存预算，插件命中 | 32 HTTP + 6 插件／10 | 127.45 / 131.71 → 20.52 / 24.02 | 163.57 / 171.56 → 163.35 / 170.68 |
| 电视，近期命中记录可用 | 25 HTTP／8 | 70.24 / 74.69 → 24.36 / 27.61 | 70.24 / 74.69 → 61.46 / 75.79 |
| 电视，无命中记录（对照） | 25 HTTP／8 | 70.23 / 74.00 → 70.27 / 74.07 | 70.23 / 74.00 → 70.27 / 74.07 |

电视有记录场景的全量 p95 多了 1.10ms，即首条更早不等于整轮尾部更快。测试只测 JVM 调度与回调，不包含真实片源、系统网络、布局、海报加载或屏幕绘制；不能用于承诺整体提速倍数。

## 复跑与真机放行

从含候选提交的仓库根目录运行。按 [构建说明](BUILD.md) 配好 Python 3、JDK 17（`JAVA_HOME`）和 Android SDK（`ANDROID_HOME`）；首次运行可能需取得固定依赖。

```bash
git worktree add --detach ../search-baseline 39ab753
git worktree add --detach ../search-candidate 154fe70
git -C ../search-baseline restore --source=154fe70 --worktree -- \
  scripts/benchmark_android_search.py \
  android-mobile/tests/SearchLatencyProbe.java android-tv/tests/SearchLatencyProbe.java
for tree in ../search-baseline ../search-candidate; do
  (
    cd "$tree"
    MARCOMOVIE_ANDROID_JAR="$ANDROID_HOME/platforms/android-36/android.jar" \
      python -X utf8 scripts/benchmark_android_search.py tv --samples 40
    MARCOMOVIE_ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar" \
      python -X utf8 scripts/benchmark_android_search.py mobile --samples 40
  )
done
```

同一台电视（含低内存机型）和手机／平板分别用相同来源、查询与网络交替测两个版本。冷启、已有记录、HTTP 命中、插件命中／慢源混合各至少 30 次；从确认搜索到**第一张可用结果卡片出现**计时，另记调度器首回调及整轮完成的 p50、p95。建议候选放行门槛：混合场景首屏 p95 至少下降 15%，HTTP／冷启动首屏和整轮 p95 不回退超过 5%，超时率与缺失来源不增加。再跑切详情返回、暂停／取消、连续改词和隐私切换，确保没有旧结果串入。只记耗时、数量和结果类型，不记录搜索词、地址、账号或令牌。
