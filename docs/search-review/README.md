# NekoMusic 搜索重构验收

对应 [12 项中文规格](SPEC.md)。基线为 937292a。先发布后端再发布网页，或用仓库默认的前后端打包方式一起发布。旧版后端不理解新的 view 请求。回退时先回退网页再回退服务端，无数据迁移。

## 变更与复查

| 项目 | 实现和主要证据 | 仍需关注 |
|---|---|---|
| P01 | TitleIndex 限制在已有候选和预算内，首尾英文词匹配时允许一次首词编辑及一个短词遗漏。TitleIndexTest 和 SearchViewsProbe 复现错拼 | 不承诺任意错拼、任意曲库都能找回 |
| P02 | 标题未满页时允许补查元数据，保留精确标题、纯编号及时间保护，强匹配不补歌词 | 上线观察额外索引负担 |
| P03 | 按艺人分组、作品数独立显示，点击后按名称查曲目 | 合作艺人使用原字段整体分组 |
| P04 | 首屏最多 50 条相关结果，满页可继续按编号查询字面和拼写，排除首屏 ID。151 首用例覆盖续页及末页 | 后续不延伸模糊及歌词排序，标签计已载入曲目，首次续查可能为空 |
| P05 | 以标题、艺人、专辑折叠，优先可播项，详情可展开编号和时长 | 同名不等于音频相同，不删除任何记录 |
| P06 | 对可播歌词命中批量提取可验证片段，Vue 文本转义 | 不连续、超长、仅拼音或未找到原文的匹配可仅有图标 |
| P07 | 下拉等待、无结果、错误、重试和取消，完整页可独立重试 | 输入法、焦点及手机触控仍需真机复核 |
| P08 | SearchText 用原字符片段渲染直接匹配和英文首字母。测试含全角、表情和 HTML 文本 | 无法定位时不虚构命中位置 |
| P09 | 歌名、编号、拼写、歌词等理由，其他信息用宽泛提示 | 不是相关度概率 |
| P10 | 六种语言统一使用艺人标签，收藏页同步 | 未改动音乐元数据 |
| P11 | 一至两个码点等待 280 ms，其余 160 ms，回车取消定时器 | 时间为防抖参数，不是用户实测延迟 |
| P12 | 独立专辑标签按名称与艺人分组，进入后查询曲目 | 不同艺人的合辑可能分组展示 |

## 已执行

- Java 27，完整编译后端主源码和测试源码。搜索 JUnit 84 项通过。使用本地依赖和 JUnit Console，未运行 Maven 全套测试。
- 单独新建 1,200 首 SQLite 模拟库与歌词索引，调用真实 doPost 和序列化，匿名请求模拟，不连生产。Rager Dream 查到 Rage Dream 和 Rage Your Dream，顺序为一次编辑在前、漏词在后。另验 RYD、520、5:20、歌词片段、分组、续页和非法参数。
- 前端 node --test tests/*.test.js 共 22 项通过，含取消和重试、旧响应、分组详情竞争、首屏游标、六语言和 Vue 服务端渲染。npm run build 成功。
- 搜索测试独立于真实 MySQL 和 Jetty 网络。未能启动本机测试浏览器，未验证改后网页的视觉表现、真实音乐播放及线上性能。

## 复跑

在仓库根目录运行，要求 Java 27、Maven 及前端依赖。

```sh
(cd frontend && node --test tests/*.test.js && npm run build)
(cd backend && mvn -Dtest='com.neko.music.search.*Test,MusicSearchRankerTest,MusicSearchHandlerTest,SearchCatalogTest,UserSearchHistoryServiceTest' test)
(cd backend && mvn dependency:build-classpath -Dmdep.outputFile=target/search-cp)
cp_search="backend/target/classes:$(cat backend/target/search-cp)"
bench=docs/music_search_optimization/bench
javac -proc:none -encoding UTF-8 -cp "$cp_search" -d backend/target/test-classes "$bench/Fixture.java" "$bench/ServletProbe.java" "$bench/SearchViewsProbe.java"
java --enable-native-access=ALL-UNNAMED -cp "backend/target/test-classes:$cp_search" SearchViewsProbe
```

## 合并前

1. [配套 API 文档 PR #4](https://github.com/FantasyNetworkCN/NekoMusicDocs/pull/4) 基于 e91ff69，已单独提交。请协调服务端上线和文档发布，避免提交无关子模块指针。
2. 用预发 MySQL 核对分组排序、查询计划、热门词响应时间和并发连接数，重点检查 LIKE 包含查询、三秒查询超时和歌词批量读取。只有上线前后同环境测量才能确认速度变化。
3. 桌面及手机各检查 RYD、Rager Dream、520、5:20、周、歌词片段。检查组合输入、取消、连续切换、失败重试、折叠与展开、下一首、禁播、收藏和下载。上线前比较匿名用户与有播放豁免权限的用户。
