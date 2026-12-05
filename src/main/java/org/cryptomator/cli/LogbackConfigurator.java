package org.cryptomator.cli;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.Configurator;
import ch.qos.logback.classic.spi.ConfiguratorRank;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.spi.ContextAwareBase;
import org.fusesource.jansi.AnsiConsole;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

@ConfiguratorRank(ConfiguratorRank.CUSTOM_HIGH_PRIORITY)
public class LogbackConfigurator extends ContextAwareBase implements Configurator {

    public static final AtomicReference<LogbackConfigurator> INSTANCE = new AtomicReference<>();

    /**
     * Configures logback without relying on the {@link Configurator} ServiceLoader SPI.
     * The SPI registration is dropped from the native image, because during image building it causes
     * logback to be initialized at build time, which trips GraalVM's "System.out was changed" check.
     */
    public static void ensureConfigured() {
        if (INSTANCE.get() != null) {
            return;
        }
        // logback initializes itself lazily, before our own configuration can run. Silence its
        // reflection-based fallback configuration, which only produces "status" noise inside the image.
        System.setProperty("logback.statusListenerClass", "ch.qos.logback.core.status.NopStatusListener");
        var context = (LoggerContext) LoggerFactory.getILoggerFactory();
        context.reset();
        var configurator = new LogbackConfigurator();
        configurator.setContext(context);
        configurator.configure(context);
    }

    private static final Map<String, Level> DEFAULT_LOG_LEVELS = Map.of( //
            Logger.ROOT_LOGGER_NAME, Level.INFO, //
            "org.cryptomator", Level.INFO, //
            "org.cryptomator.frontend.fuse.locks", Level.OFF
    );

    private static final Map<String, Level> DEBUG_LOG_LEVELS = Map.of( //
            Logger.ROOT_LOGGER_NAME, Level.DEBUG, //
            "org.cryptomator", Level.TRACE, //
            "org.cryptomator.frontend.fuse.locks", Level.OFF
    );

    @Override
    public ExecutionStatus configure(LoggerContext context) {
        if (INSTANCE.get() != null) {
            // already configured, e.g. explicitly via ensureConfigured()
            return ExecutionStatus.DO_NOT_INVOKE_NEXT_IF_ANY;
        }
        var encoder = new PatternLayoutEncoder();
        encoder.setContext(context);
        var nativeImage = System.getProperty("org.graalvm.nativeimage.imagecode") != null;
        encoder.setPattern(nativeImage ? "[%thread] %-5level %logger{15} - %msg %n" //
                : "[%thread] %highlight(%-5level) %cyan(%logger{15}) - %msg %n");
        encoder.start();

        // Keep upstream's direct Jansi setup for the JVM; native executables cannot replace System.out with Jansi.
        if (!nativeImage) {
            AnsiConsole.systemInstall();
        }

        var stdout = new ConsoleAppender<ILoggingEvent>();
        stdout.setContext(context);
        stdout.setName("STDOUT");
        stdout.setEncoder(encoder);
        stdout.start();

        // configure loggers:
        for (var loglevel : DEFAULT_LOG_LEVELS.entrySet()) {
            Logger logger = context.getLogger(loglevel.getKey());
            logger.setLevel(loglevel.getValue());
            logger.setAdditive(false);
            logger.addAppender(stdout);
        }

        //make instance accessible
        INSTANCE.compareAndSet(null, this);
        return ExecutionStatus.DO_NOT_INVOKE_NEXT_IF_ANY;
    }

    void switchToDebug() {
        setLogLevels(DEBUG_LOG_LEVELS);
    }

    /**
     * Adjust the log levels
     *
     * @param logLevels new log levels to use
     */
    private void setLogLevels(Map<String, Level> logLevels) {
        if (context instanceof LoggerContext lc) {
            for (var loglevel : logLevels.entrySet()) {
                Logger logger = lc.getLogger(loglevel.getKey());
                logger.setLevel(loglevel.getValue());
            }
        }
    }

}
