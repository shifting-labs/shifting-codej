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
package io.github.shiftinglabs.codej.cli.process.impl;

/**
 * Who started a process, in numbers that no other process gets again.
 *
 * @param pid process ID, which can be reused
 * @param id identifies this process; a process always has a higher one than its parent
 * @param version changes whenever this process starts another program; the ID where the system has no such number
 * @param parentId the process that started it, or 0 when that cannot be known
 * @param parentVersion the version that process had then
 */
record ProcessBirth(int pid, long id, long version, long parentId, long parentVersion) {}
