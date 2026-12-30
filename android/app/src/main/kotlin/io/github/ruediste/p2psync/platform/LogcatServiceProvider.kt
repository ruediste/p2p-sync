package io.github.ruediste.p2psync.platform

import android.util.Log
import io.github.ruediste.p2psync.BuildConfig
import org.slf4j.ILoggerFactory
import org.slf4j.IMarkerFactory
import org.slf4j.Marker
import org.slf4j.event.Level
import org.slf4j.helpers.BasicMarkerFactory
import org.slf4j.helpers.LegacyAbstractLogger
import org.slf4j.helpers.MessageFormatter
import org.slf4j.helpers.NOPMDCAdapter
import org.slf4j.spi.MDCAdapter
import org.slf4j.spi.SLF4JServiceProvider
import java.util.concurrent.ConcurrentHashMap

/** Writes what is logged using SLF4J to the log of Android. */
class LogcatServiceProvider : SLF4JServiceProvider {
    private val loggers = ConcurrentHashMap<String, LogcatLogger>()
    private val markers = BasicMarkerFactory()
    private val mdc = NOPMDCAdapter()

    override fun getLoggerFactory() = ILoggerFactory { name -> loggers.computeIfAbsent(name) { LogcatLogger(it) } }
    override fun getMarkerFactory(): IMarkerFactory = markers
    override fun getMDCAdapter(): MDCAdapter = mdc
    override fun getRequestedApiVersion() = "2.0.99"
    override fun initialize() {}
}

private class LogcatLogger(name: String) : LegacyAbstractLogger() {
    init {
        this.name = name
    }

    private val tag = name.substringAfterLast('.')
    private val lowest = when {
        !name.startsWith("com.github.ruediste") -> Log.WARN
        BuildConfig.DEBUG -> Log.DEBUG
        else -> Log.INFO
    }

    private fun enabled(priority: Int) = priority >= lowest

    override fun isTraceEnabled() = enabled(Log.VERBOSE)
    override fun isDebugEnabled() = enabled(Log.DEBUG)
    override fun isInfoEnabled() = enabled(Log.INFO)
    override fun isWarnEnabled() = enabled(Log.WARN)
    override fun isErrorEnabled() = enabled(Log.ERROR)
    override fun getFullyQualifiedCallerName(): String? = null

    override fun handleNormalizedLoggingCall(
        level: Level, marker: Marker?, message: String?, arguments: Array<out Any?>?, throwable: Throwable?
    ) {
        val text = if (arguments == null) message else MessageFormatter.basicArrayFormat(message, arguments)
        val priority = when (level) {
            Level.ERROR -> Log.ERROR
            Level.WARN -> Log.WARN
            Level.INFO -> Log.INFO
            Level.DEBUG -> Log.DEBUG
            Level.TRACE -> Log.VERBOSE
        }
        Log.println(priority, tag, if (throwable == null) text.orEmpty() else text + "\n" + Log.getStackTraceString(throwable))
    }
}
