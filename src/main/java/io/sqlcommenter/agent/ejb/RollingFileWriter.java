package io.sqlcommenter.agent.ejb;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Écrit des lignes dans un fichier depuis un thread dédié, avec rotation par taille
 * ({@code f.log}, {@code f.log.1}, {@code f.log.2}…).
 *
 * <p>{@link #write} ne bloque jamais : si le disque ne suit pas et que la file est pleine,
 * la ligne est abandonnée et le nombre de pertes est signalé dans le fichier.
 */
final class RollingFileWriter {

    private static final Logger LOG = Logger.getLogger(RollingFileWriter.class.getName());
    private static final int QUEUE_CAPACITY = 10000;

    private final File file;
    private final long maxBytes;
    private final int maxFiles;
    private final BlockingQueue<String> queue = new ArrayBlockingQueue<String>(QUEUE_CAPACITY);
    private final AtomicLong dropped = new AtomicLong();
    private final Thread thread;
    private volatile boolean closed;

    // Utilisés uniquement par le thread d'écriture
    private OutputStream out;
    private long size;
    private boolean failing;

    RollingFileWriter(File file, long maxBytes, int maxFiles) {
        this.file = file.getAbsoluteFile();
        this.maxBytes = maxBytes;
        this.maxFiles = maxFiles;
        this.thread = new Thread(new Runnable() { public void run() { loop(); } }, "sqlcommenter-ejb-log");
        this.thread.setDaemon(true);
        this.thread.setContextClassLoader(null);   // ne pas retenir une application
        this.thread.start();
    }

    File getFile() { return file; }

    void write(String line) {
        if (closed || !queue.offer(line)) dropped.incrementAndGet();
    }

    void close() {
        closed = true;
        try { thread.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void loop() {
        while (true) {
            try {
                String line = queue.poll(200, TimeUnit.MILLISECONDS);
                if (line == null) {
                    if (closed) break;
                    continue;
                }
                do { append(line); } while ((line = queue.poll()) != null);
                long lost = dropped.getAndSet(0);
                if (lost > 0) append("# " + lost + " appel(s) non journalisé(s) : file d'attente pleine");
                out.flush();
                failing = false;
            } catch (InterruptedException ignored) {
                // personne n'interrompt ce thread ; on continue
            } catch (Throwable t) {
                if (!failing) LOG.warning("[EjbCallLogger] Écriture impossible dans " + file + " : " + t);
                failing = true;
                closeQuietly();   // réouverture à la prochaine ligne
            }
        }
        closeQuietly();
    }

    private void append(String line) throws IOException {
        byte[] bytes = (line + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
        if (out == null) open();
        if (size > 0 && size + bytes.length > maxBytes) {
            closeQuietly();
            rotate();
            open();
        }
        out.write(bytes);
        size += bytes.length;
    }

    private void open() throws IOException {
        File dir = file.getParentFile();
        if (dir != null) dir.mkdirs();
        out  = new BufferedOutputStream(new FileOutputStream(file, true));
        size = file.length();
    }

    private void rotate() {
        for (int i = maxFiles - 1; i >= 1; i--) {
            File from = i == 1 ? file : new File(file.getPath() + "." + (i - 1));
            File to   = new File(file.getPath() + "." + i);
            to.delete();
            from.renameTo(to);
        }
        if (maxFiles == 1) file.delete();
    }

    private void closeQuietly() {
        if (out != null) try { out.close(); } catch (IOException ignored) {}
        out = null;
    }
}
