package com.autolua.engine.core.root;

import androidx.collection.LongSparseArray;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class DataCallbackManager<T> {
    public interface Callback<T> {
        void onData(int id,T data);
    }
    private static class DataHandler<T> {
        public Callback<T> callback;
        public T data;
        public boolean done;
        public boolean cancelled;
        public boolean interruptible = true;
    }
    private final LongSparseArray<DataHandler<T>> mDatas = new LongSparseArray<>();
    private final ReentrantReadWriteLock mLock = new ReentrantReadWriteLock();
    private final Lock readLock = mLock.readLock();
    private final Lock writeLock = mLock.writeLock();
    private final AtomicInteger id = new AtomicInteger(0);

    private int newID(){
        while (true) {
            int i = id.incrementAndGet();
            readLock.lock();
            try{
                if (mDatas.get(i) == null) {
                    return i;
                }
            }finally {
                readLock.unlock();
            }
        }
    }

    public int create(Callback<T> callback, boolean interruptible) {
        int i = newID();
        DataHandler<T> handler = new DataHandler<T>();
        handler.callback = callback;
        handler.interruptible = interruptible;
        writeLock.lock();
        try{
            mDatas.put(i, handler);
        }finally {
            writeLock.unlock();
        }
        return i;
    }

    public int create(Callback<T> callback) {
        return create(callback, true);
    }

    public int create(boolean interruptible) {
        return create(null, interruptible);
    }

    public int create(){
        return create(null, true);
    }

    public T waitAndRemote(int id , long timeout) throws InterruptedException {
        DataHandler<T> handler = null;
        readLock.lock();
        try{
            handler = mDatas.get(id);
        }finally {
            readLock.unlock();
        }
        if (handler == null) {
            return null;
        }
        try {
            synchronized (handler) {
                if (timeout <= 0) {
                    while (!handler.done && !handler.cancelled) {
                        handler.wait();
                    }
                } else {
                    long deadlineNanos = System.nanoTime() + timeout * 1_000_000L;
                    while (!handler.done && !handler.cancelled) {
                        long remainingNanos = deadlineNanos - System.nanoTime();
                        if (remainingNanos <= 0) {
                            break;
                        }
                        handler.wait(remainingNanos / 1_000_000L, (int) (remainingNanos % 1_000_000L));
                    }
                }
                return handler.done ? handler.data : null;
            }
        } finally {
            writeLock.lock();
            try{
                mDatas.remove(id);
            }finally {
                writeLock.unlock();
            }
        }
    }

    public boolean notify(int id, T data) {
        DataHandler<T> handler = null;
        readLock.lock();
        try{
            handler = mDatas.get(id);
        }finally {
            readLock.unlock();
        }
        if (handler == null) {
            return false;
        }
        if(handler.callback != null) {
            handler.callback.onData(id,data);
            return true;
        }
        synchronized (handler) {
            if (handler.cancelled || handler.done) {
                return false;
            }
            handler.data = data;
            handler.done = true;
            handler.notifyAll();
            return true;
        }
    }

    /**
     * Cancel and wake all pending interruptible waits (e.g. script RPCs) without removing
     * entries from mDatas; each waiter removes its own entry in waitAndRemote's finally block.
     */
    public void cancelInterruptible() {
        List<DataHandler<T>> targets = new ArrayList<>();
        readLock.lock();
        try {
            for (int i = 0; i < mDatas.size(); i++) {
                DataHandler<T> handler = mDatas.valueAt(i);
                if (handler != null && handler.callback == null && handler.interruptible) {
                    targets.add(handler);
                }
            }
        } finally {
            readLock.unlock();
        }
        for (DataHandler<T> handler : targets) {
            synchronized (handler) {
                if (!handler.done) {
                    handler.cancelled = true;
                    handler.notifyAll();
                }
            }
        }
    }

    public void clear() {
        List<DataHandler<T>> targets = new ArrayList<>();
        writeLock.lock();
        try{
            for (int i = 0; i < mDatas.size(); i++) {
                DataHandler<T> handler = mDatas.valueAt(i);
                if (handler != null) {
                    targets.add(handler);
                }
            }
            mDatas.clear();
        }finally {
            writeLock.unlock();
        }
        for (DataHandler<T> handler : targets) {
            synchronized (handler) {
                if (!handler.done) {
                    handler.cancelled = true;
                    handler.notifyAll();
                }
            }
        }
    }

    public void remove(int id) {
        DataHandler<T> handler;
        writeLock.lock();
        try{
            handler = mDatas.get(id);
            mDatas.remove(id);
        }finally {
            writeLock.unlock();
        }
        if (handler != null) {
            synchronized (handler) {
                if (!handler.done) {
                    handler.cancelled = true;
                    handler.notifyAll();
                }
            }
        }
    }

}
