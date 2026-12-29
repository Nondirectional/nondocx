#!/usr/bin/env bash
set -euo pipefail
shopt -s nullglob globstar dotglob
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

fail() {
    echo "$*" >&2
    exit 1
}

# 只使用本次构建的主产物，多个版本并存时不猜测哪个最新。
main_jar() {
    local module=$1 jar
    local -a jars=()
    for jar in "$module/target/$module"-*.jar; do
        case "$jar" in
            *-sources.jar|*-javadoc.jar|*-tests.jar|*-original.jar) continue ;;
        esac
        [[ -f "$jar" ]] && jars+=("$jar")
    done
    (( ${#jars[@]} == 1 )) || fail "$module 需要唯一的主 JAR，找到 ${#jars[@]} 个，请先执行 mvn clean verify"
    printf '%s\n' "${jars[0]}"
}

core=$(main_jar nondocx-core)
toolkit=$(main_jar nondocx-toolkit)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
work=$(realpath "$work")
mkdir "$work/empty" "$work/compiler" "$work/example"

mvn -B -ntp -pl nondocx-core org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
    -DincludeScope=runtime -Dmdep.outputFile="$work/core.cp"

# 空路径项会把当前目录加入类路径。只接受实际存在的依赖 JAR。
runtime=$(<"$work/core.cp")
[[ $runtime == /*.jar && $runtime != *$'\n'* ]] || fail "core 运行类路径为空或格式错误"
IFS=: read -r -a dependencies <<< "$runtime"
for jar in "${dependencies[@]}"; do
    [[ $jar == /*.jar && -f $jar && $jar != */nondocx-*.jar ]] || fail "不允许的 core 运行依赖 [$jar]"
done

src=nondocx-toolkit/src/main/java/io/github/nondirectional/docx/toolkit
sources=("$src"/compiler/**/*.java)
(( ${#sources[@]} > 0 )) || fail "未找到编译器源码"
sources+=("$src/ref/ReadSnapshot.java" "$src/result/ToolResultCode.java")
options=(--release 11 -encoding UTF-8 -proc:none -sourcepath "$work/empty")
isolated=(javac "${options[@]}" -classpath "$core:$runtime" -d "$work/compiler")
"${isolated[@]}" "${sources[@]}"

# 即使方法从未执行，工具层类型出现在签名中也必须使编译失败。
cat > "$work/Forbidden.java" <<'JAVA'
package io.github.nondirectional.docx.toolkit.compiler;
class Forbidden {
    io.github.nondirectional.docx.toolkit.DocxToolkit forbidden() { return null; }
}
JAVA
if "${isolated[@]}" "$work/Forbidden.java" > "$work/diagnostic" 2>&1; then
    fail "隔离编译意外接受了 DocxToolkit 依赖"
elif [[ $? != 1 ]] || ! grep -Fq 'DocxToolkit' "$work/diagnostic"; then
    cat "$work/diagnostic" >&2
    fail "负向对照未按预期因 DocxToolkit 缺失而失败"
fi
echo "隔离编译通过（${#sources[@]} 个源文件），负向对照已拒绝 DocxToolkit"

# 从主 JAR 运行同一份示例，绝不带入上一步的编译结果或 Maven 测试类路径。
cat > "$work/BoundaryCheck.java" <<'JAVA'
import io.github.nondirectional.docx.examples.CompilerExample;

public class BoundaryCheck {
    public static void main(String[] args) throws Exception {
        for (String name : new String[] {
                "com.non.chain.tool.ToolDef",
                "com.fasterxml.jackson.databind.ObjectMapper",
                "com.openai.client.OpenAIClient"}) {
            try {
                Class.forName(name, false, BoundaryCheck.class.getClassLoader());
                throw new AssertionError("隔离类路径意外包含 " + name);
            } catch (ClassNotFoundException expected) {
                // 只接受缺少该类，其余加载错误直接传播。
            }
        }
        System.out.println("已确认 ToolDef、ObjectMapper 和 OpenAIClient 均不可加载");
        CompilerExample.main(args);
    }
}
JAVA
artifacts="$core:$runtime:$toolkit"
javac "${options[@]}" -classpath "$artifacts" -d "$work/example" \
    nondocx-examples/src/main/java/io/github/nondirectional/docx/examples/CompilerExample.java \
    "$work/BoundaryCheck.java"
java -classpath "$work/example:$artifacts" BoundaryCheck
