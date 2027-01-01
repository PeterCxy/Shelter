package net.typeblog.shelter.rebuild;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class AppResetRunnerTest {
    private static final AppResetRunner.Listener IGNORE = (finished, total) -> {};

    @Test
    public void concurrencyIsBounded() throws Exception {
        List<String> packages = new ArrayList<>();
        for (int i = 0; i < 50; i++) packages.add("a.app" + i);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger max = new AtomicInteger();
        List<Integer> progress = new ArrayList<>();
        ExecutorService executor = Executors.newCachedThreadPool();
        Map<String, AppResetRunner.Result> results = new AppResetRunner((pkg, callback) -> {
            max.accumulateAndGet(running.incrementAndGet(), Math::max);
            executor.execute(() -> {
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    // ignored
                }
                running.decrementAndGet();
                callback.onFinished(AppResetRunner.Result.SUCCESS);
            });
        }, 3, 5000).run(packages, (finished, total) -> progress.add(finished));
        executor.shutdown();
        assertTrue(max.get() <= 3);
        assertEquals(50, results.size());
        assertEquals(50, progress.size());
        for (AppResetRunner.Result result : results.values()) assertEquals(AppResetRunner.Result.SUCCESS, result);
    }

    @Test
    public void timeoutDoesNotBlockTheRest() throws Exception {
        List<AppResetRunner.Callback> late = new ArrayList<>();
        Map<String, AppResetRunner.Result> results = new AppResetRunner((pkg, callback) -> {
            if (pkg.equals("stuck")) late.add(callback);
            else callback.onFinished(pkg.equals("bad") ? AppResetRunner.Result.FAILED : AppResetRunner.Result.SUCCESS);
        }, 1, 50).run(Arrays.asList("good", "stuck", "bad", "other", "other"), IGNORE);
        assertEquals(4, results.size());
        assertEquals(AppResetRunner.Result.SUCCESS, results.get("good"));
        assertEquals(AppResetRunner.Result.TIMED_OUT, results.get("stuck"));
        assertEquals(AppResetRunner.Result.FAILED, results.get("bad"));
        assertEquals(AppResetRunner.Result.SUCCESS, results.get("other"));
        late.get(0).onFinished(AppResetRunner.Result.SUCCESS);
        assertEquals(AppResetRunner.Result.TIMED_OUT, results.get("stuck"));
    }

    @Test
    public void disconnection() throws Exception {
        Map<String, AppResetRunner.Result> results = new AppResetRunner((pkg, callback) -> {
            if (pkg.equals("two")) throw new IOException();
            callback.onFinished(AppResetRunner.Result.SUCCESS);
        }, 2, 50).run(Arrays.asList("one", "two", "three"), IGNORE);
        assertEquals(AppResetRunner.Result.SUCCESS, results.get("one"));
        assertEquals(AppResetRunner.Result.NOT_ATTEMPTED, results.get("two"));
        assertEquals(AppResetRunner.Result.NOT_ATTEMPTED, results.get("three"));
    }
}
