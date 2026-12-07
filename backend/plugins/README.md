# NekoMusic 插件

插件是受信任的 Java JAR，运行在后端同一个 JVM 中。管理员上传插件等同于部署任意后端代码：插件可以
直接调用 `com.neko.music.Main` 暴露的服务、访问数据库/Redis/文件系统/网络，也可以通过字节码 Hook
修改任意后端方法。这里没有安全沙箱，只安装可信插件。

## 目录

后端以运行目录为基准使用 `./plugins`：

- 本地从 `backend/` 启动：`backend/plugins/`
- 容器内运行目录为 `/app`：`/app/plugins/`

JAR、`state.json`、`data/<插件ID>/` 都是运行时数据，不提交到 Git。

## JAR 结构

```text
my-plugin.jar
├── neko-plugin.json
└── com/example/MyPlugin.class
```

`neko-plugin.json`：

```json
{
  "apiVersion": 1,
  "id": "my-plugin",
  "name": "示例插件",
  "version": "1.0.0",
  "mainClass": "com.example.MyPlugin",
  "description": "示例插件",
  "author": "Neko"
}
```

`id` 只能使用小写字母、数字、点、下划线和连字符，最多 64 字符。

## 构建依赖（推荐）

插件 API 已独立发布为公开 Maven 仓库，无需依赖完整后端 JAR：

```text
https://fantasynetworkcn.github.io/NekoMusic-Plugin-SDK/
```

```text
cn.nekocore.nekomusic:plugin-api:1.0.1
```

Maven：

```xml
<repositories>
  <repository>
    <id>nekomusic-plugin-sdk</id>
    <url>https://fantasynetworkcn.github.io/NekoMusic-Plugin-SDK/</url>
  </repository>
</repositories>

<dependency>
  <groupId>cn.nekocore.nekomusic</groupId>
  <artifactId>plugin-api</artifactId>
  <version>1.0.1</version>
  <scope>provided</scope>
</dependency>
```

Gradle：

```kotlin
repositories {
    maven("https://fantasynetworkcn.github.io/NekoMusic-Plugin-SDK/")
}

dependencies {
    compileOnly("cn.nekocore.nekomusic:plugin-api:1.0.1")
}
```

SDK 仓库与示例插件：

```text
https://github.com/FantasyNetworkCN/NekoMusic-Plugin-SDK
```

如果插件直接调用 `com.neko.music.service.*`、`Main` 或其他后端内部类，编译时仍需要额外
`provided` / `compileOnly` 对应的后端 JAR；运行时由 NekoMusic 宿主提供，不能打进插件。

## 生命周期

```java
package com.example;

import com.neko.music.plugin.api.NekoPlugin;
import com.neko.music.plugin.api.PluginContext;

public final class MyPlugin implements NekoPlugin {
    @Override
    public void onLoad(PluginContext context) {
        context.logger().info("插件已加载");
    }

    @Override
    public void onEnable() {
    }

    @Override
    public void onDisable() {
    }

    @Override
    public void onUnload() {
    }
}
```

## 路由

注册 `"/hello"` 后，实际地址是 `/api/plugin/my-plugin/hello`。插件卸载时路由自动移除。

```java
context.routes().get("/hello", (request, response) -> {
    response.setContentType("application/json;charset=UTF-8");
    response.getWriter().write("{\"hello\":\"neko\"}");
});
```

需要固定路径时注册绝对路由，不需要直接操作 Jetty：

```java
context.routes().getAbsolute("/api/ad", (request, response) -> {
    response.setContentType("application/json;charset=UTF-8");
    response.getWriter().write("{\"ok\":true}");
});
```

`/api/admin`、`/api/plugin`、`/sso`、`/update` 为保留路径，插件不能覆盖。绝对路由在插件卸载时
同样会自动移除。

`/api/plugin/*` 默认带 `Cache-Control: private, no-store`。插件如要覆盖缓存头，需要自行保证契约。

## 数据库

`PluginContext.dataSource()` 提供主库标准 JDBC `DataSource`，插件无需依赖后端数据库实现：

```java
try (var connection = context.dataSource().getConnection();
     var statement = connection.prepareStatement("SELECT 1")) {
    statement.execute();
}
```

插件不得关闭全局连接池。涉及业务数据修改时，应自行使用事务并遵守当前数据库结构。

## 方法 Hook

Hook 可以修改参数、返回值与异常，也可以在原方法执行前直接替换结果。目标可以是任意后端方法，
但不能 Hook JDK 和插件运行时自身。

构造器也支持 Hook，但 `before` 在 `super(...)` / `this(...)` 完成后执行，构造器不能被整体跳过；
返回值和异常仍可通过 `after` / `error` 处理。静态初始化器只有在注册 Hook 后首次加载类时才会命中。

```java
import com.neko.music.plugin.api.HookResult;
import com.neko.music.service.ExampleService;

context.hooks()
    .target(ExampleService.class)
    .method("calculate", int.class)
    .priority(100)
    .before(call -> {
        call.arguments()[0] = 42;
        return HookResult.proceed();
    })
    .after((call, result) -> result)
    .error((call, error) -> error)
    .install();
```

- `before` 返回 `HookResult.proceed()`：继续执行原方法。
- `before` 返回 `HookResult.replace(value)`：跳过原方法并直接返回 `value`。
- `after` 可以替换返回值。
- `error` 可以替换抛出的 `Throwable`。
- 多个插件 Hook 同一方法时按 `priority` 升序执行。

## 事件与调度

```java
context.events().subscribe(
    com.neko.music.plugin.api.ServerStartedEvent.class,
    event -> context.logger().info("HTTP 服务已启动: {}", event.startedAt()));

context.scheduler().scheduleAtFixedRate(
    () -> context.logger().info("tick"),
    0, 60, java.util.concurrent.TimeUnit.SECONDS);
```

插件停用时，调度器、事件订阅、路由与 Hook 都会由宿主统一注销。

## 启动要求

方法 Hook 依赖 Java Agent。项目入口脚本已经使用：

```bash
java -javaagent:/app/backend.jar -jar /app/backend.jar
```

如果直接运行后端 JAR 而没有加 `-javaagent:<同一个后端JAR>`，插件生命周期、路由与事件仍然可用，
但 Hook 注册会明确失败。
