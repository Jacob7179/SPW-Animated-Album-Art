package com.spw.animated.album.art;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.MBeanServerDelegate;
import javax.management.MBeanServerNotification;
import javax.management.NotificationListener;
import javax.management.ObjectName;

/** Publishes the host track's selected video to AMLL's optional protocol 1 receiver. */
final class AmllCoverPublisher implements AutoCloseable {
    private static final String PROVIDER = "com.spw.animated.album.art";
    private static final String STRING = String.class.getName();
    private final ObjectName receiver = new ObjectName("io.github.gaboron.amllspw:type=CoverReceiver,version=1");

    private record Cover(String track, String audio, Path video) {}

    private final MBeanServer server = ManagementFactory.getPlatformMBeanServer();
    private final AtomicLong receiverGeneration = new AtomicLong();
    private final NotificationListener listener = (notification, handback) -> receiverGeneration.incrementAndGet();
    private final Consumer<String> log;
    private Cover accepted;
    private long acceptedGeneration;
    private boolean closed;

    AmllCoverPublisher(Consumer<String> log) throws JMException {
        this.log = log;
        server.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, listener,
            notification -> notification instanceof MBeanServerNotification event
                && receiver.equals(event.getMBeanName()), null);
    }

    boolean isActive() {
        try {
            return server.isRegistered(receiver) && Boolean.TRUE.equals(server.getAttribute(receiver, "Active"));
        } catch (JMException | RuntimeException unavailable) {
            return false;
        }
    }

    synchronized void update(String track, String audio, Path video) {
        if (closed) return;
        long generation = receiverGeneration.get();
        if (generation != acceptedGeneration) accepted = null;
        try {
            if (!server.isRegistered(receiver) || !Boolean.TRUE.equals(server.getAttribute(receiver, "Active"))) {
                accepted = null;
                return;
            }
            if (video == null || !Files.isRegularFile(video) || !Files.isReadable(video)) {
                clearAccepted();
                return;
            }
            Cover cover = new Cover(track == null ? "" : track, audio == null ? "" : audio,
                video.toAbsolutePath().normalize());
            if (cover.equals(accepted)) return;
            if (submit(cover)) {
                accepted = cover;
                acceptedGeneration = generation;
                log.accept("AMLL accepted animated cover: " + cover.video());
            } else {
                clearAccepted();
            }
        } catch (JMException | RuntimeException unavailable) {
            // Registration and playback can change before the next poll.
        }
    }

    private boolean submit(Cover cover) throws JMException {
        String path = cover.video().toString();
        try {
            return Boolean.TRUE.equals(server.invoke(receiver, "submitCoverWithMode",
                new Object[]{PROVIDER, cover.track(), cover.audio(), path, "replace"},
                new String[]{STRING, STRING, STRING, STRING, STRING}));
        } catch (javax.management.ReflectionException unsupportedOperation) {
            // Early protocol 1 receivers only expose submitCover and use replacement rendering.
            if (!(unsupportedOperation.getCause() instanceof NoSuchMethodException)) throw unsupportedOperation;
            return Boolean.TRUE.equals(server.invoke(receiver, "submitCover",
                new Object[]{PROVIDER, cover.track(), cover.audio(), path},
                new String[]{STRING, STRING, STRING, STRING}));
        }
    }

    private void clearAccepted() throws JMException {
        Cover cover = accepted;
        accepted = null;
        if (cover == null || acceptedGeneration != receiverGeneration.get()) return;
        server.invoke(receiver, "clearCover", new Object[]{PROVIDER, cover.track(), cover.audio()},
            new String[]{STRING, STRING, STRING});
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            clearAccepted();
        } catch (JMException | RuntimeException unavailable) {
            // The receiver may already be stopping.
        } finally {
            try {
                server.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, listener);
            } catch (JMException | RuntimeException unavailable) {
                // The listener may already have been removed.
            }
        }
    }
}
