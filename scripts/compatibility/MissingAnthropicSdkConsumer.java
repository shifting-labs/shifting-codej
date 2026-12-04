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

import io.github.shiftinglabs.codej.ClaudeApi;

import java.nio.file.Path;

/** Runs with the jar and its required dependencies only: building ClaudeApi must name the missing Anthropic SDK. */
public final class MissingAnthropicSdkConsumer
{
    private MissingAnthropicSdkConsumer() {}

    public static void main(String[] args)
    {
        try {
            ClaudeApi.builder().model("claude-test").apiKey(() -> "test-key").stateDirectory(Path.of(args[0])).build().close();
        }
        catch (IllegalStateException expected) {
            if (!expected.getMessage().contains("com.anthropic:anthropic-java-core:")) {
                throw expected;
            }
            System.out.println("PASS " + expected.getMessage());
            return;
        }
        throw new AssertionError("ClaudeApi was built without Anthropic's Java SDK");
    }
}
