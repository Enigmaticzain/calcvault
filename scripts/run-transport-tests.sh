#!/usr/bin/env bash
#
# Runs the network transport tests without Android Studio or the Gradle
# distribution (which is unreachable on networks that block
# services.gradle.org).
#
# What it does:
#   1. installs a standalone Kotlin compiler and a JRE from npm/PyPI, which are
#      reachable;
#   2. builds the small Android/JSON/JUnit stubs the transport code needs;
#   3. compiles the transport sources + tests and runs them.
#
# In CI, prefer `./gradlew :app:testDebugUnitTest`. This script exists so the
# same 87 assertions can be run in a restricted sandbox — it is not a
# replacement for the real Android build.
#
# Usage: scripts/run-transport-tests.sh [--keep]
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="${TRANSPORT_TEST_WORK:-/tmp/calcvault-transport-tests}"
KOTLIN_VERSION="2.2.10"

cd "$REPO_ROOT"

say() { printf '\n== %s\n' "$1"; }

say "work directory: $WORK"
mkdir -p "$WORK"/{astubs,harness/kt,out}

# ── toolchain ────────────────────────────────────────────────────────────────
if [ ! -x "$WORK/kotlinc/bin/kotlinc" ]; then
  say "installing kotlin-compiler $KOTLIN_VERSION (npm)"
  ( cd "$WORK" && npm install --silent --no-fund --no-audit "kotlin-compiler@$KOTLIN_VERSION" )
fi
KOTLINC_HOME="$WORK/node_modules/kotlin-compiler"
KOTLIN_LIB="$KOTLINC_HOME/lib"

# coroutines must be supplied by the caller: it is not on npm/pypi, and the
# Gradle/Maven hosts are usually the thing that is blocked. Point
# COROUTINES_JAR at any kotlinx-coroutines-core-jvm jar.
if [ -z "${COROUTINES_JAR:-}" ]; then
  for candidate in "$KOTLIN_LIB"/kotlinx-coroutines-core-jvm.jar "$WORK"/kotlinx-coroutines-core-jvm.jar; do
    if [ -f "$candidate" ]; then COROUTINES_JAR="$candidate"; break; fi
  done
fi
if [ -z "${COROUTINES_JAR:-}" ] || [ ! -f "$COROUTINES_JAR" ]; then
  echo "error: set COROUTINES_JAR to a kotlinx-coroutines-core-jvm jar" >&2
  echo "       (Gradle resolves it normally; this script cannot download it)" >&2
  exit 1
fi

if [ ! -x "$WORK/jdk/bin/java" ]; then
  say "installing a JRE (jdk4py via pip)"
  python3 -m pip install --quiet --target "$WORK/jdkpkg" jdk4py
  JDK_SRC="$WORK/jdkpkg/jdk4py/java-runtime"
  mkdir -p "$WORK/jdk"
  cp -r "$JDK_SRC"/. "$WORK/jdk"/
fi
JAVA_HOME="$WORK/jdk"
export JAVA_HOME PATH="$JAVA_HOME/bin:$KOTLINC_HOME/bin:$PATH"

# ── stubs ────────────────────────────────────────────────────────────────────
# The transport layer is deliberately JVM-only, but a few Android types leak in
# (Base64 utils, Log, Context prefs). These stubs are the minimum that lets the
# real sources compile unchanged.
# Always rewritten: they are generated, tiny, and must track the source tests.
rm -rf "$WORK/astubs"; mkdir -p "$WORK/astubs"
if true; then
  say "writing framework stubs"
  python3 - "$WORK/astubs" <<'PY'
import sys, pathlib
out = pathlib.Path(sys.argv[1])
FILES = {}

FILES['Json.kt'] = '''
package org.json

class JSONException(message: String) : Exception(message)

class JSONObject {
    private val map = LinkedHashMap<String, Any?>()
    constructor()
    constructor(text: String) { parse(text) }
    private fun parse(text: String) {
        val t = text.trim()
        if (!t.startsWith("{")) throw JSONException("not an object")
        var i = 1
        while (i < t.length) {
            while (i < t.length && (t[i] == ',' || t[i].isWhitespace())) i++
            if (i >= t.length || t[i] == '}') break
            val keyEnd = t.indexOf('"', i + 1)
            val key = t.substring(i + 1, keyEnd)
            i = t.indexOf(':', keyEnd) + 1
            while (i < t.length && t[i].isWhitespace()) i++
            val value: Any?
            if (t[i] == '"') {
                val sb = StringBuilder(); i++
                while (i < t.length && t[i] != '"') {
                    if (t[i] == '\\\\') i++
                    sb.append(t[i]); i++
                }
                i++
                value = sb.toString()
            } else {
                val start = i
                while (i < t.length && t[i] != ',' && t[i] != '}') i++
                val raw = t.substring(start, i).trim()
                value = raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: raw.toBooleanStrictOrNull()
            }
            map[key] = value
        }
    }
    fun put(k: String, v: Any?): JSONObject { map[k] = v; return this }
    fun optString(k: String): String = optString(k, "")
    fun optString(k: String, d: String): String = map[k]?.toString() ?: d
    fun optInt(k: String): Int = optInt(k, 0)
    fun optInt(k: String, d: Int): Int = (map[k] as? Number)?.toInt() ?: d
    fun optLong(k: String): Long = optLong(k, 0L)
    fun optLong(k: String, d: Long): Long = (map[k] as? Number)?.toLong() ?: d
    fun optBoolean(k: String): Boolean = optBoolean(k, false)
    fun optBoolean(k: String, d: Boolean): Boolean = map[k] as? Boolean ?: d
    fun has(k: String): Boolean = map.containsKey(k)
    fun isNull(k: String): Boolean = map[k] == null
    fun remove(k: String): Any? = map.remove(k)
    fun keys(): Iterator<String> = map.keys.iterator()
    fun length(): Int = map.size
    override fun toString(): String = map.entries.joinToString(",", "{", "}") { (k, v) ->
        "\\"" + k + "\\":" + when (v) {
            is String -> "\\"" + v.replace("\\\\", "\\\\\\\\").replace("\\"", "\\\\\\"") + "\\""
            null -> "null"
            else -> v.toString()
        }
    }
}

class JSONArray {
    private val items = ArrayList<Any?>()
    constructor()
    constructor(text: String) { throw JSONException("not implemented") }
    fun length(): Int = items.size
    fun optJSONObject(i: Int): JSONObject? = items.getOrNull(i) as? JSONObject
    fun optString(i: Int): String = items.getOrNull(i)?.toString() ?: ""
    fun put(v: Any?): JSONArray { items.add(v); return this }
    override fun toString(): String = items.joinToString(",", "[", "]") { it?.toString() ?: "null" }
}
'''

FILES['AndroidLog.kt'] = '''
package android.util

object Log {
    @JvmStatic fun d(tag: String, msg: String): Int = 0
    @JvmStatic fun e(tag: String, msg: String): Int = 0
    @JvmStatic fun w(tag: String, msg: String): Int = 0
    @JvmStatic fun i(tag: String, msg: String): Int = 0
}
'''

FILES['AndroidContent.kt'] = '''
package android.content

interface SharedPreferences {
    fun getString(key: String, def: String?): String?
    fun getBoolean(key: String, def: Boolean): Boolean
    fun getInt(key: String, def: Int): Int
    fun getLong(key: String, def: Long): Long
    fun edit(): Editor
    interface Editor {
        fun putString(key: String, value: String?): Editor
        fun putBoolean(key: String, value: Boolean): Editor
        fun putInt(key: String, value: Int): Editor
        fun putLong(key: String, value: Long): Editor
        fun remove(key: String): Editor
        // void in the real API; a Unit member shadows the stdlib `apply` scope
        // function here, which is exactly the resolution the production code
        // relies on when it writes `editor.putX(...).apply()`.
        fun apply()
        fun commit(): Boolean
    }
}

open class Context {
    open val applicationContext: Context get() = this
    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        throw UnsupportedOperationException()
}
'''

FILES['Harness.kt'] = '''
package harnekit

annotation class Test

fun assertTrue(message: String?, condition: Boolean) {
    if (!condition) throw AssertionError(message ?: "expected true")
}
fun assertTrue(condition: Boolean) = assertTrue(null, condition)
fun assertFalse(message: String?, condition: Boolean) {
    if (condition) throw AssertionError(message ?: "expected false")
}
fun assertFalse(condition: Boolean) = assertFalse(null, condition)
fun assertEquals(message: String?, expected: Any?, actual: Any?) {
    if (expected != actual) throw AssertionError("$message expected=$expected actual=$actual")
}
fun assertEquals(expected: Any?, actual: Any?) = assertEquals(null, expected, actual)
fun assertNull(message: String?, value: Any?) {
    if (value != null) throw AssertionError(message ?: "expected null")
}
fun assertNull(value: Any?) = assertNull(null, value)
fun assertNotNull(message: String?, value: Any?) {
    if (value == null) throw AssertionError(message ?: "expected non-null")
}
fun assertNotNull(value: Any?) = assertNotNull(null, value)
fun assertNotEquals(message: String?, unexpected: Any?, actual: Any?) {
    if (unexpected == actual) throw AssertionError("$message did not expect=$unexpected")
}
fun assertNotEquals(unexpected: Any?, actual: Any?) = assertNotEquals(null, unexpected, actual)
fun assertArrayEquals(message: String?, expected: ByteArray?, actual: ByteArray?) {
    if (expected == null || actual == null || !expected.contentEquals(actual)) {
        throw AssertionError("$message byte arrays differ")
    }
}
fun assertArrayEquals(expected: ByteArray?, actual: ByteArray?) = assertArrayEquals(null, expected, actual)
fun fail(message: String?) { throw AssertionError(message ?: "failed") }
'''

FILES['Assume.kt'] = '''
package harness

object Assume {
    @JvmStatic fun assumeTrue(message: String, condition: Boolean) {
        if (!condition) throw SkipTest(message)
    }
}
class SkipTest(message: String) : RuntimeException(message)
'''

for name, body in FILES.items():
    (out / name).write_text(body.lstrip())
PY
fi

# The three live tests boot the real Node relay, so its dependencies must be
# present. Without them those tests skip (never fail) — run them for real.
if [ ! -d signaling-server/node_modules/ws ]; then
  say "installing relay server dependencies (for the live tests)"
  ( cd signaling-server && npm install --silent --no-fund --no-audit ) || \
    echo "warning: could not install relay dependencies; live tests will skip"
fi

# ── tests ────────────────────────────────────────────────────────────────────
say "mirroring tests into the harness"
python3 - "$REPO_ROOT" "$WORK/harness/kt" <<'PY'
import sys, re, glob, os, pathlib
root, dest = sys.argv[1], pathlib.Path(sys.argv[2])
for path in dest.glob('*.kt'):
    path.unlink()
for source in glob.glob(os.path.join(root, 'app/src/test/java/com/calcvault/network/transport/*.kt')):
    if os.path.basename(source) == 'UiContractCheck.kt':
        continue           # compile-only check, needs the WebRTC adapter
    text = open(source).read()
    text = text.replace('import org.junit.Test', 'import harnekit.Test')
    for name in ['assertEquals', 'assertNotEquals', 'assertArrayEquals', 'assertFalse',
                 'assertNotNull', 'assertNull', 'assertTrue', 'fail']:
        text = text.replace('import org.junit.Assert.' + name, 'import harnekit.' + name)
    text = text.replace('import org.junit.Assume.assumeTrue', 'import harness.Assume.assumeTrue')
    text = re.sub(r'import org\.junit\.[A-Za-z.]+', '', text)
    (dest / os.path.basename(source)).write_text(text)
print('mirrored', len(list(dest.glob('*.kt'))), 'files')
PY

# ── compile & run ────────────────────────────────────────────────────────────
say "compiling"
TRANSPORT_SOURCES=$(ls app/src/main/java/com/calcvault/network/transport/*.kt \
  | grep -v -e AndroidWebRtcTransport.kt -e TransportSessionFactory.kt \
            -e OkHttpPushSocketFactory.kt)
rm -rf "$WORK/out"; mkdir -p "$WORK/out"

kotlinc \
  "$WORK"/astubs/*.kt \
  $TRANSPORT_SOURCES \
  app/src/main/java/com/calcvault/utils/SessionManager.kt \
  "$WORK"/harness/kt/*.kt \
  -cp "$COROUTINES_JAR" \
  -d "$WORK/out"

say "running"
CLASSES=$(find "$WORK/out" -path '*network/transport*Test.class' \
  | sed "s#$WORK/out/##; s/\.class$//; s#/#.#g" | grep -v '\$' | sort)

if [ -z "$CLASSES" ]; then
  echo "no test classes found" >&2
  exit 1
fi

# A tiny runner: JUnit is not installable offline, so this reflects over the
# compiled test classes and invokes every annotated method.
cat > "$WORK/harness/Runner.kt" <<'RUNNER'
package harness

fun main(args: Array<String>) {
    var pass = 0; var failCount = 0; var skip = 0
    val failures = mutableListOf<String>()
    for (className in args) {
        val clazz = Class.forName(className)
        val instance = clazz.getDeclaredConstructor().newInstance()
        for (method in clazz.declaredMethods.sortedBy { it.name }) {
            if (method.annotations.none { it.annotationClass.simpleName == "Test" }) continue
            val label = "${clazz.simpleName}.${method.name}"
            try {
                method.invoke(instance)
                pass++
                println("PASS $label")
            } catch (error: java.lang.reflect.InvocationTargetException) {
                val cause = error.targetException
                if (cause.javaClass.simpleName == "SkipTest") {
                    skip++
                    println("SKIP $label: ${cause.message}")
                } else {
                    failCount++
                    failures += "$label: $cause"
                    println("FAIL $label: $cause")
                }
            }
        }
    }
    println("\nTOTAL pass=$pass fail=$failCount skip=$skip")
    failures.forEach { println("  FAILED: $it") }
    if (failCount > 0) kotlin.system.exitProcess(1)
}
RUNNER

kotlinc "$WORK/harness/Runner.kt" -cp "$WORK/out" -d "$WORK/runner"
java -cp "$WORK/out:$WORK/runner:$KOTLIN_LIB/kotlin-stdlib.jar:$COROUTINES_JAR" harness.RunnerKt $CLASSES
