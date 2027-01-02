package androidx.test.ext.junit.runners

import com.ethran.notable.desktop.Desktop
import org.junit.runners.BlockJUnit4ClassRunner
import org.junit.runners.model.FrameworkMethod
import org.junit.runners.model.Statement

/**
 * In place of Android's own in `desktopTest`: runs an Android test as any other, once [Desktop] has started, unless it is
 * marked `@NeedsAndroid`.
 */
class AndroidJUnit4(type: Class<*>) : BlockJUnit4ClassRunner(type) {
    init {
        Desktop.start()
    }

    // By its name, as it is with the Android tests.
    private fun Array<Annotation>.needAndroid() = any { it.annotationClass.simpleName == "NeedsAndroid" }

    override fun isIgnored(child: FrameworkMethod) =
        super.isIgnored(child) || child.annotations.needAndroid() || testClass.annotations.needAndroid()

    override fun methodBlock(method: FrameworkMethod): Statement {
        val test = super.methodBlock(method)
        return object : Statement() {
            override fun evaluate() {
                test.evaluate()
                Desktop.failOnCrashes()
            }
        }
    }
}
