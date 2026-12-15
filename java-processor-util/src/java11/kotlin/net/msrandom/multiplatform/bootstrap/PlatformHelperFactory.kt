@file:Suppress("JAVA_MODULE_DOES_NOT_EXPORT_PACKAGE")

package net.msrandom.multiplatform.bootstrap

import com.sun.tools.javac.code.Symbol
import com.sun.tools.javac.comp.Check
import com.sun.tools.javac.processing.JavacProcessingEnvironment
import sun.misc.Unsafe
import javax.annotation.processing.ProcessingEnvironment
import javax.lang.model.element.Element
import javax.lang.model.element.TypeElement
import javax.lang.model.util.Elements

internal fun createPlatformHelper(): PlatformHelper = Java11PlatformHelper()

@Suppress("unused")
private class MethodStub {
    private var override = false
}

private object Java11ElementRemover : ElementRemover {
    override fun invoke(processingEnvironment: ProcessingEnvironment, element: TypeElement) {
        Check.instance((processingEnvironment as JavacProcessingEnvironment).context).removeCompiled(element as Symbol.ClassSymbol)
    }
}

private class Java11PlatformHelper : PlatformHelper {
    private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }[null] as Unsafe

    override val elementRemover: ElementRemover
        get() = Java11ElementRemover

    override fun addExports(processorClass: Class<*>) {
        val jdkCompilerModule = ModuleLayer.boot().findModule("jdk.compiler").get()
        val ownModule: Any = processorClass.module

        val requiredPackages = arrayOf(
            "com.sun.tools.javac.api",
            "com.sun.tools.javac.code",
            "com.sun.tools.javac.comp",
            "com.sun.tools.javac.main",
            "com.sun.tools.javac.model",
            "com.sun.tools.javac.processing",
            "com.sun.tools.javac.tree",
            "com.sun.tools.javac.util",
        )

        val addExports = Module::class.java.getDeclaredMethod("implAddExports", String::class.java, Module::class.java)

        unsafe.putBooleanVolatile(addExports, unsafe.objectFieldOffset(MethodStub::class.java.getDeclaredField("override")), true)

        for (pkg in requiredPackages) {
            addExports.invoke(jdkCompilerModule, pkg, ownModule)
        }
    }

    override fun isGenerated(processingEnvironment: ProcessingEnvironment, element: Element) =
        processingEnvironment.elementUtils.getOrigin(element) != Elements.Origin.EXPLICIT
}
