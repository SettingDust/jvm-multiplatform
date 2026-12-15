package net.msrandom.multiplatform.bootstrap

import javax.annotation.processing.ProcessingEnvironment
import javax.annotation.processing.Processor
import javax.annotation.processing.RoundEnvironment
import javax.lang.model.SourceVersion
import javax.lang.model.element.TypeElement

abstract class AnnotationProcessorBootstrapBase : Processor {
    abstract val processorClass: Class<*>

    private lateinit var processor: Lazy<BootstappedProcessor>

    // Compatible with any version higher than at least 8
    override fun getSupportedSourceVersion(): SourceVersion =
        SourceVersion.latestSupported().coerceAtLeast(SourceVersion.RELEASE_8)

    override fun init(processingEnv: ProcessingEnvironment) {
        // javac initializes discovered processors even when none of their annotations are present.
        processor = lazy(LazyThreadSafetyMode.NONE) {
            val platformHelper = createPlatformHelper()
            platformHelper.addExports(processorClass)
            val constructor = processorClass.getConstructor(
                ProcessingEnvironment::class.java,
                PlatformHelper::class.java,
                Map::class.java,
            )
            constructor.newInstance(processingEnv, platformHelper, processingEnv.options) as BootstappedProcessor
        }
    }

    override fun process(annotations: MutableSet<out TypeElement>, roundEnvironment: RoundEnvironment): Boolean {
        processor.value.process(roundEnvironment)

        return true
    }
}
