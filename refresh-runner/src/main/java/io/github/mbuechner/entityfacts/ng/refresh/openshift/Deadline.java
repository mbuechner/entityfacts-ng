/*
 * SPDX-License-Identifier: Apache-2.0
 * Project contact: Michael Büchner, Deutsche Digitale Bibliothek (https://github.com/mbuechner)
 * Project development assisted by OpenAI Codex (GPT-6).
 */
package io.github.mbuechner.entityfacts.ng.refresh.openshift;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Shares a monotonic time budget across HTTP exchanges and pauses between status checks.
 * @param endNanos deadline in the same time base as {@link System#nanoTime()}
 */
public record Deadline(long endNanos) {
    /** Starts a budget measured with the monotonic clock. */
    public static Deadline after(Duration timeout) {
        return new Deadline(System.nanoTime() + timeout.toNanos());
    }

    /** @return whether the shared time budget has run out */
    public boolean expired() {
        return endNanos - System.nanoTime() <= 0;
    }

    /** @return a deadline limited by both the remaining time and the per-operation limit */
    public Deadline cappedAt(Duration limit) {
        long now = System.nanoTime();
        return new Deadline(now + Math.min(limit.toNanos(), endNanos - now));
    }

    /** Pauses for at most the remaining budget. */
    public void pause(Duration interval) throws InterruptedException {
        TimeUnit.NANOSECONDS.sleep(Math.min(interval.toNanos(), endNanos - System.nanoTime()));
    }

    /** Waits for both headers and the response body and cancels an unfinished exchange on timeout. */
    public <T> HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> body)
            throws IOException, InterruptedException {
        if (expired()) throw new HttpTimeoutException("HTTP request deadline expired");
        // On JDK 25 the request timeout alone does not cover a stalled response body.
        var response = client.sendAsync(request, body);
        try {
            return response.get(endNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException timedOut) {
            throw new HttpTimeoutException("HTTP response timed out");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException io) throw io;
            throw new IOException("HTTP request failed", failed.getCause());
        } finally {
            if (!response.isDone()) response.cancel(true);
        }
    }
}
