#!/bin/bash
# 拍照阅卷 —— 核心逻辑的 JVM 单元测试
# 不需要设备，跑的是纯 Java 的判定逻辑（识别校验 / 题型分流 / 置信度合成 / 自检 / 归一化）
#
# 用法：./test/run-tests.sh
set -e
cd "$(dirname "$0")/.."
ROOT=$(pwd)

SDK="${ANDROID_HOME:-$HOME/AppData/Local/Android/Sdk}"
[ -d "$SDK" ] || SDK="/c/Users/yuesf1/AppData/Local/Android/Sdk"
PLATFORM="$SDK/platforms/android-34/android.jar"

JSON_JAR="test/lib/json.jar"
if [ ! -f "$JSON_JAR" ]; then
  echo "缺少 $JSON_JAR（org.json 的 JVM 实现），先下载："
  echo "  mkdir -p test/lib && curl -sL -o $JSON_JAR https://repo1.maven.org/maven2/org/json/json/20231013/json-20231013.jar"
  exit 1
fi

mkdir -p build/test

# android.jar 里的 org.json 是 stub（运行时报 Stub!），测试要用真实实现。
# 合并成一个 jar，运行时让 json.jar 排在前面即可。
if [ ! -f build/android.jar ] || [ "$PLATFORM" -nt build/android.jar ]; then
  cp "$PLATFORM" build/android.jar
  (cd build && jar uf android.jar -C ../test/lib json.jar)
fi

echo "[1/2] 编译测试"
javac -encoding UTF-8 -nowarn -cp build/android.jar -d build/test \
  java/com/yuesf/grader/Grade.java \
  java/com/yuesf/grader/RecognizeCheck.java \
  java/com/yuesf/grader/Model.java \
  java/com/yuesf/grader/Bands.java \
  java/com/yuesf/grader/DeviceModel.java \
  java/com/yuesf/grader/Store.java \
  test/com/yuesf/grader/CoreTest.java

echo "[2/2] 运行"
java -Dfile.encoding=UTF-8 -cp "build/test;$JSON_JAR;build/android.jar" com.yuesf.grader.CoreTest
