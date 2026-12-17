package com.autolua.engine.core.root;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DataCallbackManagerTest {

    @Test(timeout = 5000)
    public void notifyBeforeWaitDoesNotLoseWakeup() throws Exception {
        DataCallbackManager<String> manager = new DataCallbackManager<>();
        int id = manager.create();
        assertTrue(manager.notify(id, "ok"));
        assertEquals("ok", manager.waitAndRemote(id, 0));
    }

    @Test(timeout = 5000)
    public void notifyNullBeforeWaitReturnsImmediately() throws Exception {
        DataCallbackManager<String> manager = new DataCallbackManager<>();
        int id = manager.create();
        assertTrue(manager.notify(id, null));
        assertNull(manager.waitAndRemote(id, 0));
    }

    @Test(timeout = 5000)
    public void cancelInterruptibleWakesOnlyInterruptibleWaiters() throws Exception {
        DataCallbackManager<String> manager = new DataCallbackManager<>();
        int interruptibleId = manager.create(true);
        int nonInterruptibleId = manager.create(false);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch started = new CountDownLatch(2);
        try {
            Future<String> f1 = pool.submit(() -> {
                started.countDown();
                return manager.waitAndRemote(interruptibleId, 0);
            });
            Future<String> f2 = pool.submit(() -> {
                started.countDown();
                return manager.waitAndRemote(nonInterruptibleId, 0);
            });
            assertTrue(started.await(1, TimeUnit.SECONDS));
            Thread.sleep(50);

            manager.cancelInterruptible();
            assertNull(f1.get(1, TimeUnit.SECONDS));
            assertFalse(manager.notify(interruptibleId, "late"));
            assertFalse(f2.isDone());

            assertTrue(manager.notify(nonInterruptibleId, "delivered"));
            assertEquals("delivered", f2.get(1, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 5000)
    public void cancelBeforeWaitPreventsHangAndRejectsLateNotify() throws Exception {
        DataCallbackManager<String> manager = new DataCallbackManager<>();
        int id = manager.create(true);
        manager.cancelInterruptible();
        assertFalse(manager.notify(id, "late"));
        assertNull(manager.waitAndRemote(id, 0));
    }

    @Test(timeout = 5000)
    public void clearWakesNonInterruptibleWaiters() throws Exception {
        DataCallbackManager<String> manager = new DataCallbackManager<>();
        int id = manager.create(false);
        AtomicReference<String> result = new AtomicReference<>("unset");
        Thread t = new Thread(() -> {
            try {
                result.set(manager.waitAndRemote(id, 0));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        Thread.sleep(50);
        manager.clear();
        t.join(1000);
        assertFalse(t.isAlive());
        assertNull(result.get());
    }

    @Test(timeout = 10000)
    public void concurrentNotifyAndWaitNeverDeadlocks() throws Exception {
        DataCallbackManager<Integer> manager = new DataCallbackManager<>();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 2000; i++) {
                final int val = i;
                final int id = manager.create();
                pool.execute(() -> manager.notify(id, val));
                assertEquals(Integer.valueOf(val), manager.waitAndRemote(id, 0));
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
