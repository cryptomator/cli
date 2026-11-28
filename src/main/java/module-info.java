open module org.cryptomator.cli {
    requires org.cryptomator.cryptofs;
    requires org.cryptomator.frontend.fuse;
    requires info.picocli;
    requires org.slf4j;
    requires org.cryptomator.integrations.api;
    requires org.fusesource.jansi;
    requires ch.qos.logback.core;
    requires ch.qos.logback.classic;
    requires org.cryptomator.cryptolib;

    provides java.nio.file.spi.FileSystemProvider with org.cryptomator.cli.LazyCryptoFileSystemProvider;
}
