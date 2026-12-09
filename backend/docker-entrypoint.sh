#!/bin/sh
set -eu

if [ -n "${NEKO_JAR_PATH:-}" ]; then
    JAR_PATH="$NEKO_JAR_PATH"
elif [ -f /app/backend.jar ]; then
    JAR_PATH=/app/backend.jar
elif [ -f /app/backend-1.0-SNAPSHOT.jar ]; then
    JAR_PATH=/app/backend-1.0-SNAPSHOT.jar
else
    JAR_PATH=/opt/neko/backend.jar
fi

case "$JAR_PATH" in
    /*) ;;
    *) JAR_PATH="/app/$JAR_PATH" ;;
esac

if [ ! -f "$JAR_PATH" ] || [ ! -r "$JAR_PATH" ]; then
    echo "找不到可读取的后端 JAR：$JAR_PATH" >&2
    echo "请检查 NEKO_JAR_PATH，或确认数据目录中存在 backend-1.0-SNAPSHOT.jar" >&2
    exit 1
fi

# 堆用固定值而不是容器内存的百分比：经典声纹索引是只读映射的文件页（可被内核回收），
# 增量构建与旧格式转换期间还会临时占用原生内存。按百分比设置会让“堆上限 + 原生内存”
# 超过 cgroup 限额，结果是容器被内核直接杀掉，而不是 JVM 先做 GC。
# 需要调整时设置 NEKO_JAVA_HEAP_MAX / NEKO_JAVA_HEAP_INITIAL（如 3g、768m）。
JAVA_HEAP_MAX="${NEKO_JAVA_HEAP_MAX:-1536m}"
JAVA_HEAP_INITIAL="${NEKO_JAVA_HEAP_INITIAL:-256m}"

echo "启动 NekoMusic 后端 JAR：$JAR_PATH（堆上限 $JAVA_HEAP_MAX）"
exec java -server \
    -javaagent:"$JAR_PATH" \
    --enable-native-access=ALL-UNNAMED \
    -XX:+UseG1GC \
    -XX:MaxGCPauseMillis=25 \
    -Xms"$JAVA_HEAP_INITIAL" \
    -Xmx"$JAVA_HEAP_MAX" \
    -XX:+DisableExplicitGC \
    -Dfile.encoding=UTF-8 \
    -Dsun.jnu.encoding=UTF-8 \
    -Djava.awt.headless=true \
    -jar "$JAR_PATH" "$@"
