/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.shiftinglabs.codej.cli.driver;

import io.github.shiftinglabs.codej.McpServerStatus;
import io.github.shiftinglabs.codej.McpSignIn;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/**
 * A provider's browser sign-in that finishes when the provider reports the server connected. The provider listens for the browser's
 * return in its own process, which {@code close} stops once the sign-in finished, failed, timed out or was cancelled.
 */
public final class PolledMcpSignIn
        implements McpSignIn
{
    private static final Duration POLL = Duration.ofMillis(500);

    private final URI url;
    private final CompletableFuture<McpServerStatus> result = new CompletableFuture<>();
    private final Runnable close;

    public PolledMcpSignIn(URI url, String server, Supplier<McpServerStatus> status, Duration timeout, Runnable close)
    {
        this.url = requireNonNull(url, "url is null");
        requireNonNull(status, "status is null");
        this.close = requireNonNull(close, "close is null");
        Instant deadline = Instant.now().plus(timeout);
        Thread.ofVirtual().name("mcp-sign-in-" + server).start(() -> {
            try {
                while (!result.isDone()) {
                    McpServerStatus current = status.get();
                    if (current.state() == McpServerStatus.State.CONNECTED) {
                        result.complete(current);
                    }
                    else if (Instant.now().isAfter(deadline)) {
                        result.completeExceptionally(new AgentUnavailableException("The sign-in to " + server + " was not finished in time"));
                    }
                    else {
                        Thread.sleep(POLL);
                    }
                }
            }
            catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                result.completeExceptionally(new AgentUnavailableException("The sign-in to " + server + " was interrupted"));
            }
            catch (RuntimeException failure) {
                result.completeExceptionally(failure);
            }
            finally {
                close.run();
            }
        });
    }

    @Override
    public URI url()
    {
        return url;
    }

    @Override
    public CompletionStage<McpServerStatus> result()
    {
        return result.minimalCompletionStage();
    }

    @Override
    public void cancel()
    {
        if (result.completeExceptionally(new AgentUnavailableException("The sign-in was cancelled"))) {
            close.run();
        }
    }
}
