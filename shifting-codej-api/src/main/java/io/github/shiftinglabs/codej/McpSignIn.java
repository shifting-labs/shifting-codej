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
package io.github.shiftinglabs.codej;

import java.net.URI;
import java.util.concurrent.CompletionStage;

/**
 * A browser sign-in to an MCP server that the agent started with {@link Agent#mcpSignIn(McpServer)} and is waiting for. The agent
 * listens on this machine for the browser's return and keeps the sign-in in its own profile; nothing passes through you.
 */
public interface McpSignIn
        extends AutoCloseable
{
    /**
     * The page to open in the user's browser.
     *
     * @return the server's authorization page
     */
    URI url();

    /**
     * Completes with the server's status once the agent stored the sign-in, or exceptionally with an {@link AgentException} when
     * the sign-in failed, was cancelled, or was not finished in time.
     *
     * @return the result
     */
    CompletionStage<McpServerStatus> result();

    /** Stops waiting for the browser; {@link #result()} then fails. Does nothing once the sign-in finished. */
    void cancel();

    /** Cancels the sign-in if it is still waiting. */
    @Override
    default void close()
    {
        cancel();
    }
}
