package net.typeblog.shelter.rebuild;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

// Clears the data of many applications, a few at a time. Knows nothing about Android.
public class AppResetRunner {
    public enum Result {
        SUCCESS,
        FAILED,
        // Shelter itself, device admins, or essential parts of the system
        PROTECTED,
        NOT_INSTALLED,
        NOT_SUPPORTED,
        // Android did not tell us in time. The data may or may not have been cleared.
        TIMED_OUT,
        // Never started because the work profile went away
        NOT_ATTEMPTED;

        public static Result parse(String name) {
            for (Result r : values()) {
                if (r.name().equals(name)) return r;
            }
            return FAILED;
        }
    }

    public interface Callback {
        void onFinished(Result result);
    }

    public interface Resetter {
        // Must not block for long. Throws if the work profile can't be reached.
        void reset(String packageName, Callback callback) throws Exception;
    }

    public interface Listener {
        void onProgress(int finished, int total);
    }

    private final Resetter mResetter;
    private final int mConcurrency;
    private final long mTimeoutMillis;

    public AppResetRunner(Resetter resetter, int concurrency, long timeoutMillis) {
        mResetter = resetter;
        mConcurrency = concurrency;
        mTimeoutMillis = timeoutMillis;
    }

    // Blocks until there is a result for each of the packages
    public Map<String, Result> run(Collection<String> packages, Listener listener) throws InterruptedException {
        LinkedHashSet<String> unique = new LinkedHashSet<>(packages);
        Map<String, AtomicReference<Result>> slots = new LinkedHashMap<>();
        Semaphore running = new Semaphore(mConcurrency);
        Semaphore finished = new Semaphore(0);
        boolean disconnected = false;
        int reported = 0;

        for (String packageName : unique) {
            AtomicReference<Result> slot = new AtomicReference<>();
            slots.put(packageName, slot);
            if (disconnected) {
                slot.set(Result.NOT_ATTEMPTED);
                finished.release();
                continue;
            }
            // If all of the slots stay occupied for that long, give up on waiting, and not on the
            // rest of the applications: every one of them has its own result in the end.
            boolean acquired = running.tryAcquire(mTimeoutMillis, TimeUnit.MILLISECONDS);
            try {
                mResetter.reset(packageName, (result) -> {
                    // Late or repeated callbacks must not count
                    if (slot.compareAndSet(null, result)) {
                        finished.release();
                        if (acquired) running.release();
                    }
                });
            } catch (Exception e) {
                disconnected = true;
                if (slot.compareAndSet(null, Result.NOT_ATTEMPTED)) finished.release();
            }
            while (finished.tryAcquire()) listener.onProgress(++reported, unique.size());
        }

        while (reported < unique.size() && finished.tryAcquire(mTimeoutMillis, TimeUnit.MILLISECONDS)) {
            listener.onProgress(++reported, unique.size());
        }

        Map<String, Result> ret = new LinkedHashMap<>();
        for (Map.Entry<String, AtomicReference<Result>> e : slots.entrySet()) {
            e.getValue().compareAndSet(null, Result.TIMED_OUT);
            ret.put(e.getKey(), e.getValue().get());
        }
        return ret;
    }
}
