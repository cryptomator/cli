package org.cryptomator.cli;

import org.cryptomator.cryptofs.CryptoFileSystem;
import org.cryptomator.cryptofs.CryptoFileSystemProvider;
import org.cryptomator.cryptolib.api.MasterkeyLoadingFailedException;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessMode;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.spi.FileSystemProvider;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * Registered as the {@code cryptomator} file system provider instead of {@link CryptoFileSystemProvider}.
 * <p>
 * In a GraalVM native image the {@link java.nio.file.FileSystems} provider registry is initialized at build time,
 * which instantiates every registered provider during image building. A {@link CryptoFileSystemProvider} created
 * that way carries a {@link java.security.SecureRandom} seeded on the build machine, i.e. a predictable PRNG for
 * every file name written by the resulting executable. This class only holds a lazily created delegate, so the real
 * provider (and its CSPRNG) is created on first use at run time.
 */
public class LazyCryptoFileSystemProvider extends FileSystemProvider {

    private static final String SCHEME = "cryptomator";

    private volatile CryptoFileSystemProvider delegate;

    private CryptoFileSystemProvider delegate() {
        var d = delegate;
        if (d == null) {
            synchronized (this) {
                d = delegate;
                if (d == null) {
                    d = new CryptoFileSystemProvider();
                    delegate = d;
                }
            }
        }
        return d;
    }

    @Override
    public String getScheme() {
        return SCHEME;
    }

    @Override
    public FileSystem newFileSystem(URI uri, Map<String, ?> env) throws IOException {
        try {
            return delegate().newFileSystem(uri, env);
        } catch (MasterkeyLoadingFailedException e) {
            throw new IOException(e);
        }
    }

    @Override
    public FileSystem getFileSystem(URI uri) {
        return delegate().getFileSystem(uri);
    }

    @Override
    public Path getPath(URI uri) {
        return delegate().getPath(uri);
    }

    @Override
    public FileSystem newFileSystem(Path path, Map<String, ?> env) throws IOException {
        try {
            return delegate().newFileSystem(path, env);
        } catch (MasterkeyLoadingFailedException e) {
            throw new IOException(e);
        }
    }

    @Override
    public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        return delegate().newByteChannel(path, options, attrs);
    }

    @Override
    public FileChannel newFileChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        return delegate().newFileChannel(path, options, attrs);
    }

    @Override
    public AsynchronousFileChannel newAsynchronousFileChannel(Path path, Set<? extends OpenOption> options, ExecutorService executor, FileAttribute<?>... attrs) throws IOException {
        return delegate().newAsynchronousFileChannel(path, options, executor, attrs);
    }

    @Override
    public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
        return delegate().newDirectoryStream(dir, filter);
    }

    @Override
    public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
        delegate().createDirectory(dir, attrs);
    }

    @Override
    public void delete(Path path) throws IOException {
        delegate().delete(path);
    }

    @Override
    public void copy(Path source, Path target, CopyOption... options) throws IOException {
        delegate().copy(source, target, options);
    }

    @Override
    public void move(Path source, Path target, CopyOption... options) throws IOException {
        delegate().move(source, target, options);
    }

    @Override
    public boolean isSameFile(Path path, Path path2) throws IOException {
        return delegate().isSameFile(path, path2);
    }

    @Override
    public boolean isHidden(Path path) throws IOException {
        return delegate().isHidden(path);
    }

    @Override
    public FileStore getFileStore(Path path) throws IOException {
        return delegate().getFileStore(path);
    }

    @Override
    public void checkAccess(Path path, AccessMode... modes) throws IOException {
        delegate().checkAccess(path, modes);
    }

    @Override
    public void createSymbolicLink(Path link, Path target, FileAttribute<?>... attrs) throws IOException {
        delegate().createSymbolicLink(link, target, attrs);
    }

    @Override
    public Path readSymbolicLink(Path link) throws IOException {
        return delegate().readSymbolicLink(link);
    }

    @Override
    public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
        return delegate().getFileAttributeView(path, type, options);
    }

    @Override
    public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options) throws IOException {
        return delegate().readAttributes(path, type, options);
    }

    @Override
    public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
        return delegate().readAttributes(path, attributes, options);
    }

    @Override
    public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
        delegate().setAttribute(path, attribute, value, options);
    }

    /**
     * Only for symmetry with the cryptofs API; not part of {@link FileSystemProvider}.
     */
    public CryptoFileSystem newCryptoFileSystem(URI uri, Map<String, ?> env) throws IOException {
        try {
            return delegate().newFileSystem(uri, env);
        } catch (MasterkeyLoadingFailedException e) {
            throw new IOException(e);
        }
    }
}
