package com.ethran.notable.desktop

import android.os.Looper
import com.android.ide.common.rendering.api.ILayoutLog
import com.android.layoutlib.bridge.Bridge
import net.bytebuddy.dynamic.loading.ClassInjector
import net.bytebuddy.jar.asm.ClassReader
import net.bytebuddy.jar.asm.ClassWriter
import net.bytebuddy.jar.asm.commons.ClassRemapper
import net.bytebuddy.jar.asm.commons.Remapper
import java.io.File
import java.lang.invoke.MethodHandles
import java.lang.reflect.Proxy

/** Android's own `android.graphics` on this computer: what Android Studio draws its previews with. */
internal object Layoutlib {
    private val data = File(System.getProperty("layoutlib"), "data")

    fun start() {
        nameBuild()
        val native = data.resolve(
            when {
                "Linux" in OS -> "linux/lib64"
                "Mac" in OS -> if (System.getProperty("os.arch") == "aarch64") "mac-arm/lib64" else "mac/lib64"
                else -> "win/lib64"
            }
        )
        // An x86 processor: tests of the pens that only run on ARM are skipped, as on an emulator.
        val properties = mapOf(
            "ro.build.version.sdk" to "36", "ro.build.version.sdk_full" to "36.0", "ro.build.version.release" to "16",
            "ro.build.version.codename" to "REL", "ro.build.version.all_codenames" to "REL",
            "ro.build.version.known_codenames" to "", "ro.build.type" to "user", "ro.build.tags" to "release-keys",
            "ro.product.cpu.abilist" to "x86_64", "ro.product.cpu.abilist64" to "x86_64", "ro.product.cpu.abilist32" to "",
        )
        val started = Bridge().init(
            properties, File(data, "fonts"), native.path, only("icu"), File(data, "hyphen-data").path,
            arrayOf(only("keyboards")), emptyMap(), errorLog(),
        )
        check(started) { "layoutlib did not start" }
    }

    private fun only(folder: String): String = checkNotNull(File(data, folder).listFiles()).single().path

    private fun errorLog() = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ILayoutLog::class.java)) { _, method, args ->
        if (method.name in setOf("error", "warning", "fidelityWarning"))
            System.err.println("layoutlib ${method.name}: ${args?.filterNotNull()?.joinToString()}")
        null
    } as ILayoutLog

    /** Layoutlib has `android.os.Build` as `_Original_Build`, and its parts alike: gives them their names back. */
    private fun nameBuild() {
        val androidOs = ClassInjector.UsingLookup.of(MethodHandles.privateLookupIn(Looper::class.java, MethodHandles.lookup()))
        for (name in listOf("Build", "Build\$Partition", "Build\$VERSION", "Build\$VERSION_CODES", "Build\$VERSION_CODES_FULL")) {
            val original = checkNotNull(Looper::class.java.getResourceAsStream("_Original_$name.class")) { "layoutlib has no $name" }
            val renamed = ClassWriter(0)
            original.use { ClassReader(it.readBytes()) }.accept(
                ClassRemapper(renamed, object : Remapper() {
                    override fun map(type: String) = type.replace("android/os/_Original_", "android/os/")
                }), 0,
            )
            androidOs.injectRaw(mapOf("android.os.$name" to renamed.toByteArray()))
        }
    }

    private val OS = System.getProperty("os.name")
}
