# Removing Guava from the published jar

Status: plan. Jackson is an ordinary dependency and the Anthropic SDK an optional one; Guava is the
last library the published jar carries, renamed to `io.github.shiftinglabs.codej.internal.google`.
Removing it from main sources leaves a jar with only our own classes and no relocation at all.

## Decisions

- Main sources use the JDK instead of Guava. Tests may keep Guava in `test` scope; it never ships.
- No new dependency replaces it. A missing helper goes in the existing `cli.driver.Checks`, or next
  to its only caller.
- Behavior stays the same: error messages, iteration order, null rejection and file-deletion safety.
  Where the JDK differs, the replacement keeps Guava's behavior rather than the JDK default.
- One module per pull request, smallest first, so each stays reviewable and is checked by the
  existing suites and `scripts/check-compatibility.py`.

## What is used today

Main sources: 18 files in `shifting-codej-api`, 109 in `shifting-codej-cli`, 22 in `shifting-codej`.
Tests: 48 files, which can keep Guava.

| Guava API | Main uses | Replacement | Watch for |
| --- | --- | --- | --- |
| `Preconditions.checkArgument`, `checkState` | 113 | `Checks.checkArgument`/`checkState` with Guava's lenient `%s` template | `String.format` fails on a stray `%` and on argument-count mismatches; Guava does not |
| `ImmutableList`, `toImmutableList` | 76 | `List.copyOf`, `List.of`, `Stream.toList()` | `Stream.toList()` accepts nulls; use `List.copyOf` where nulls must fail |
| `ImmutableSet`, `ImmutableMap`, `toImmutableSet` | 84 call sites | `Collections.unmodifiableSet/Map` over `LinkedHashSet/LinkedHashMap` | `Set.copyOf`/`Map.copyOf`/`Map.of` have no stable iteration order, and `Set.of`/`Map.of` throw on duplicates |
| `Hashing.sha256`, `HashCode`, `HashingInputStream/OutputStream` | 17 | `MessageDigest`, `HexFormat`, `DigestInputStream/OutputStream` | Hex must stay lowercase; hashes feed stored state and profile names |
| `MoreFiles.deleteRecursively(…, ALLOW_INSECURE)`, `asByteSource` | 7 | A `deleteRecursively` helper on `Files.walkFileTree`, and `Files.newInputStream` | Must delete symbolic links, never follow them; Guava uses `SecureDirectoryStream` where the JDK provides one |
| `Resources` | 3 | `Class.getResourceAsStream(…).readAllBytes()` | Fail clearly when the resource is missing |
| `Ascii`, `Splitter`, `Maps`, `Longs`, `Comparators`, `Throwables`, `MoreExecutors` | 12 | `Locale.ROOT` case mapping, `String.split` with `Pattern.quote`, plain maps, `Long`, `Comparator`, `Runnable::run` | `Splitter.on(", ")` keeps empty parts; `String.split` drops trailing ones unless the limit is -1 |

Nine main files use an ordered Guava set or map in the same file as JSON or hashing. Those are
audited first: changing their order would change wire bodies, schema fingerprints or stored state.

## Plan

- [ ] Add `checkArgument`/`checkState` with Guava's `%s` formatting to `cli.driver.Checks`, with a
      test of the message forms used today (extra arguments, `%` in text, `null` arguments).
- [ ] Add a symlink-safe `deleteRecursively` and its test: a link inside the tree pointing outside
      it is removed and its target is untouched.
- [ ] `shifting-codej-api` (18 files): replace Guava, then add `com.google.common` to its
      Checkstyle `IllegalImport` list so it cannot return.
- [ ] `shifting-codej` (22 files): replace Guava, including `CodexBinary`'s hashing and deletion,
      and add the same Checkstyle rule.
- [ ] `shifting-codej-cli` (109 files): audit the nine ordered-collection files first, then replace
      Guava, and add the Checkstyle rule.
- [ ] Move Guava to `test` scope in all three modules, drop it from the shade `includes` and
      `relocations`, and drop the Guava exclusions from the root `dependencyManagement`.
- [ ] Shade then only merges the three modules: change `check_shading` in
      `scripts/check-compatibility.py` to require that nothing is under `internal/`, and update the
      CI packaging step, CONTRIBUTING and the README's install notes.
- [ ] Run `mvn verify`, `mvn -Ppublish package -DskipTests` and the compatibility checker; record
      the jar size.

## Not in scope

- Replacing Guava in tests.
- Publishing the three modules as separate artifacts instead of one merged jar.
- Any change to public API types: none of them expose Guava today.
