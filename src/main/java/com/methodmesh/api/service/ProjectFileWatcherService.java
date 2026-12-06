package com.methodmesh.api.service;

import com.methodmesh.api.dto.ProjectReloadEventDto;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class ProjectFileWatcherService {

    private static final Logger log = LoggerFactory.getLogger(ProjectFileWatcherService.class);
    private static final long DEBOUNCE_MILLIS = 400L;

    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService debounceExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "methodmesh-watcher-debounce");
        t.setDaemon(true);
        return t;
    });

    private final Object lock = new Object();
    private WatchService watchService;
    private Thread watcherThread;
    private ScheduledFuture<?> pendingReload;
    private final Set<String> pendingChangedFiles = new LinkedHashSet<>();

    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);

        Runnable remove = () -> emitters.remove(emitter);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(ex -> remove.run());

        try {
            emitter.send(SseEmitter.event().name("connected").data("ok"));
        } catch (IOException e) {
            emitters.remove(emitter);
        }

        return emitter;
    }

    public void broadcastReload(ProjectReloadEventDto event) {
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name("project-reloaded")
                        .data(event));
            } catch (IOException | IllegalStateException e) {
                emitters.remove(emitter);
            }
        }
    }

    public void watch(Path projectRoot, List<String> relativeSourceRoots, Consumer<List<String>> onJavaFilesChanged) {
        synchronized (lock) {
            stopWatchingInternal();

            try {
                WatchService ws = FileSystems.getDefault().newWatchService();
                Map<WatchKey, Path> keyToDir = new ConcurrentHashMap<>();

                for (String relRoot : relativeSourceRoots) {
                    Path absRoot = ".".equals(relRoot) ? projectRoot : projectRoot.resolve(relRoot).normalize();
                    if (Files.isDirectory(absRoot)) {
                        registerTree(ws, absRoot, keyToDir);
                    }
                }

                if (keyToDir.isEmpty()) {
                    ws.close();
                    return;
                }

                this.watchService = ws;
                Thread thread = new Thread(
                        () -> runWatchLoop(ws, projectRoot, keyToDir, onJavaFilesChanged),
                        "methodmesh-file-watcher"
                );
                thread.setDaemon(true);
                thread.start();
                this.watcherThread = thread;
            } catch (IOException e) {
                log.warn("Could not start file watcher for {}: {}", projectRoot, e.getMessage());
            }
        }
    }

    public void stopWatching() {
        synchronized (lock) {
            stopWatchingInternal();
        }
    }

    @PreDestroy
    public void shutdown() {
        stopWatching();
        debounceExecutor.shutdownNow();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // Ignore completion errors on shutdown
            }
        }
        emitters.clear();
    }

    private void stopWatchingInternal() {
        if (pendingReload != null) {
            pendingReload.cancel(false);
            pendingReload = null;
        }
        pendingChangedFiles.clear();

        if (watchService != null) {
            try {
                watchService.close();
            } catch (IOException ignored) {
                // Ignore close failures
            }
            watchService = null;
        }
        if (watcherThread != null) {
            watcherThread.interrupt();
            watcherThread = null;
        }
    }

    private void registerTree(WatchService ws, Path rootDir, Map<WatchKey, Path> keyToDir) throws IOException {
        Files.walkFileTree(rootDir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                WatchKey key = dir.register(
                        ws,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        StandardWatchEventKinds.ENTRY_DELETE
                );
                keyToDir.put(key, dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void runWatchLoop(
            WatchService ws,
            Path projectRoot,
            Map<WatchKey, Path> keyToDir,
            Consumer<List<String>> onJavaFilesChanged
    ) {
        while (!Thread.currentThread().isInterrupted()) {
            WatchKey key;
            try {
                key = ws.take();
            } catch (InterruptedException | ClosedWatchServiceException e) {
                return;
            }

            Path dir = keyToDir.get(key);
            if (dir == null) {
                key.reset();
                continue;
            }

            List<String> javaChanges = new ArrayList<>();
            for (WatchEvent<?> event : key.pollEvents()) {
                WatchEvent.Kind<?> kind = event.kind();
                if (kind == StandardWatchEventKinds.OVERFLOW) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Path name = ((WatchEvent<Path>) event).context();
                Path child = dir.resolve(name);

                if (kind == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(child)) {
                    try {
                        registerTree(ws, child, keyToDir);
                    } catch (IOException ignored) {
                        // Ignore transient directories
                    }
                    continue;
                }

                String fileNameStr = name.toString();
                if (fileNameStr.endsWith(".java") || fileNameStr.endsWith(".kt")) {
                    String relative = projectRoot.relativize(child).toString().replace('\\', '/');
                    javaChanges.add(relative);
                }
            }

            if (!javaChanges.isEmpty()) {
                scheduleReload(javaChanges, onJavaFilesChanged);
            }

            boolean valid = key.reset();
            if (!valid) {
                keyToDir.remove(key);
                if (keyToDir.isEmpty()) {
                    return;
                }
            }
        }
    }

    private void scheduleReload(List<String> changedFiles, Consumer<List<String>> onJavaFilesChanged) {
        synchronized (lock) {
            pendingChangedFiles.addAll(changedFiles);
            if (pendingReload != null) {
                pendingReload.cancel(false);
            }
            pendingReload = debounceExecutor.schedule(() -> {
                List<String> snapshot;
                synchronized (lock) {
                    snapshot = new ArrayList<>(pendingChangedFiles);
                    pendingChangedFiles.clear();
                    pendingReload = null;
                }
                if (!snapshot.isEmpty()) {
                    try {
                        onJavaFilesChanged.accept(snapshot);
                    } catch (Exception e) {
                        log.warn("Auto-reload failed: {}", e.getMessage());
                    }
                }
            }, DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS);
        }
    }
}
