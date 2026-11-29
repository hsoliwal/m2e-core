/*******************************************************************************
 * Copyright (c) 2026 Contributors to the Synexia Project.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/.
 *
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.m2e.core.project.configurator;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Set;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IResourceDelta;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;

/**
 * A read-only snapshot of Eclipse's original resource delta, owned by the
 * Eclipse workspace and independent of Maven's version or compiler runtime.
 * It does not run a builder or infer that Maven goals can be skipped.
 */
public final class M3WorkspaceDelta {
  public static final int MAX_CHANGES = 65_536;

  /** Same byte admission budget as the Maven-owned M3-IDE-DELTA-V1 reader. */
  private static final int MAX_PACKET_BYTES = 8 * 1024 * 1024;

  public enum Kind { ADDED, MODIFIED, DELETED }

  public record Change(String projectRelativePath, Kind kind) {
    public Change {
      projectRelativePath = checkedPath(projectRelativePath);
      kind = Objects.requireNonNull(kind, "kind");
    }
  }

  /**
   * @param projectName Eclipse's original project name
   * @param buildKind Eclipse's original build kind
   * @param deltaComplete whether the captured file delta covers this build kind
   * @param changes immutable, lexicographically ordered file changes
   */
  public record Snapshot(String projectName, int buildKind, boolean deltaComplete, List<Change> changes) {
    public Snapshot {
      projectName = Objects.requireNonNull(projectName, "projectName");
      if(projectName.isBlank()) {
        throw new IllegalArgumentException("empty project name");
      }
      if(projectName.length() > 256 || projectName.chars().anyMatch(Character::isISOControl)) {
        throw new IllegalArgumentException("invalid project name for external exchange");
      }
      validateUnicode(projectName);
      Objects.requireNonNull(changes, "changes");
      if(changes.size() > MAX_CHANGES) {
        throw new IllegalArgumentException("Eclipse delta exceeds source-owned row budget");
      }
      changes = List.copyOf(changes);
    }

    /**
     * Original owner changes in the M3-IDE-DELTA-V1 wire format.
     * No source hashing or Maven 4 runtime is required in this Eclipse bundle.
     */
    public byte[] toExchangeBytes() {
      String kind = switch(buildKind) {
        case IncrementalProjectBuilder.FULL_BUILD -> "FULL";
        case IncrementalProjectBuilder.CLEAN_BUILD -> "CLEAN";
        case IncrementalProjectBuilder.INCREMENTAL_BUILD -> "INCREMENTAL";
        case IncrementalProjectBuilder.AUTO_BUILD -> "AUTO";
        default -> throw new IllegalArgumentException("unsupported Eclipse build kind");
      };
      String project64 = Base64.getUrlEncoder().withoutPadding()
          .encodeToString(projectName.getBytes(StandardCharsets.UTF_8));
      StringBuilder text = new StringBuilder("M3-IDE-DELTA-V1\n")
          .append("provider\teclipse.m2e\n")
          .append("project64\t").append(project64).append('\n')
          .append("kind\t").append(kind).append('\n')
          .append("complete\t").append(deltaComplete).append('\n');
      String previous = null;
      for(Change change : changes) {
        if(previous != null && previous.compareTo(change.projectRelativePath()) >= 0) {
          throw new IllegalArgumentException("unorderable Eclipse source changes");
        }
        // Every UTF-8 character requires at least one byte per UTF-16 code unit.
        // Admit the bound before growing intermediate text for an IDE packet.
        int rowChars = "change\t".length() + change.kind().name().length()
            + change.projectRelativePath().length() + 2;
        if(text.length() > MAX_PACKET_BYTES - rowChars) {
          throw new IllegalArgumentException("external IDE exchange byte budget exceeded");
        }
        text.append("change\t").append(change.kind()).append('\t')
            .append(change.projectRelativePath()).append('\n');
        previous = change.projectRelativePath();
      }
      byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
      if(bytes.length > MAX_PACKET_BYTES) {
        throw new IllegalArgumentException("external IDE exchange byte budget exceeded");
      }
      return bytes;
    }

    /** A host delta is never permission to skip a Maven goal. */
    public boolean authorizesMavenGoalSkipping() {
      return false;
    }
  }

  private M3WorkspaceDelta() {}

  /**
   * Captures only the owner-supplied delta. For FULL/CLEAN, null or truncated
   * deltas, returned coverage is false: the caller must reconcile normally.
   */
  public static Snapshot capture(IProject project, int buildKind, IResourceDelta delta, IProgressMonitor monitor)
      throws CoreException {
    Objects.requireNonNull(project, "project");
    if(monitor != null && monitor.isCanceled()) {
      throw new OperationCanceledException();
    }
    String name = project.getName();
    if(buildKind == IncrementalProjectBuilder.FULL_BUILD
        || buildKind == IncrementalProjectBuilder.CLEAN_BUILD || delta == null) {
      return new Snapshot(name, buildKind, false, List.of());
    }
    if(buildKind != IncrementalProjectBuilder.INCREMENTAL_BUILD
        && buildKind != IncrementalProjectBuilder.AUTO_BUILD) {
      return new Snapshot(name, buildKind, false, List.of());
    }

    Map<String, Change> changed = new TreeMap<>();
    boolean[] complete = {true};
    delta.accept(node -> {
      if(monitor != null && monitor.isCanceled()) {
        throw new OperationCanceledException();
      }
      IResource resource = node.getResource();
      if(resource == null) {
        complete[0] = false;
        return true;
      }
      // A removed/added container may have no child file deltas to traverse.
      // Moves/replacements may also invalidate source roots and classpaths.
      int kindCode = node.getKind();
      int flags = node.getFlags();
      if((flags & (IResourceDelta.MOVED_FROM | IResourceDelta.MOVED_TO | IResourceDelta.REPLACED)) != 0) {
        complete[0] = false;
      }
      if(resource.getType() != IResource.FILE) {
        if(kindCode == IResourceDelta.ADDED || kindCode == IResourceDelta.REMOVED) {
          complete[0] = false;
        }
        return true;
      }
      Kind kind = switch(kindCode) {
        case IResourceDelta.ADDED -> Kind.ADDED;
        case IResourceDelta.CHANGED -> Kind.MODIFIED;
        case IResourceDelta.REMOVED -> Kind.DELETED;
        default -> null;
      };
      if(kind == null) {
        complete[0] = false;
        return true;
      }
      // Marker-only workspace updates are not a source content modification.
      if(kind == Kind.MODIFIED && flags == IResourceDelta.MARKERS) {
        return true;
      }
      if(resource.isLinked(IResource.CHECK_ANCESTORS) || resource.isDerived(IResource.CHECK_ANCESTORS)) {
        complete[0] = false;
      }
      String path = checkedPath(resource.getProjectRelativePath().toPortableString());
      if(changed.size() == MAX_CHANGES && !changed.containsKey(path)) {
        complete[0] = false;
        return false;
      }
      Change previous = changed.putIfAbsent(path, new Change(path, kind));
      if(previous != null) {
        // Inconsistent or duplicated callbacks cannot prove complete coverage.
        complete[0] = false;
      }
      return true;
    });
    List<Change> snapshot = new ArrayList<>(Math.min(changed.size(), MAX_CHANGES));
    int index = 0;
    for(Change change : changed.values()) {
      if(index++ == MAX_CHANGES) {
        break;
      }
      snapshot.add(change);
    }
    return new Snapshot(name, buildKind, complete[0], snapshot);
  }

  /**
   * Explicitly export one original Eclipse delta to a caller-selected project
   * file, without registering any new builder, watcher or filesystem scanner.
   *
   * Existing matching bytes are idempotent; conflicting paths are never
   * overwritten. Parents must already exist and contain no symbolic links.
   * The recipient must treat the packet as untrusted, advisory evidence.
   */
  public static Path writeSnapshot(Snapshot snapshot, Path projectRoot, Path packetFile) throws IOException {
    Objects.requireNonNull(snapshot, "snapshot");
    Path root = Objects.requireNonNull(projectRoot, "projectRoot").toRealPath();
    Path requested = Objects.requireNonNull(packetFile, "packetFile");
    Path file = (requested.isAbsolute() ? requested : root.resolve(requested)).normalize();
    if(!file.startsWith(root) || file.equals(root)) {
      throw new IOException("IDE packet destination must be project-local");
    }
    Path cursor = root;
    for(Path segment : root.relativize(file)) {
      cursor = cursor.resolve(segment);
      if(Files.isSymbolicLink(cursor)) {
        throw new IOException("IDE packet destination traverses a symbolic link");
      }
    }
    if(!Files.isDirectory(file.getParent(), LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("IDE packet parent must already exist");
    }
    byte[] expected = snapshot.toExchangeBytes();
    if(Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      BasicFileAttributes attributes = Files.readAttributes(
          file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if(!attributes.isRegularFile() || attributes.size() != expected.length) {
        throw new IOException("conflicting IDE packet destination");
      }
      try(InputStream input = Channels.newInputStream(
          Files.newByteChannel(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
        if(Arrays.equals(input.readNBytes(expected.length + 1), expected)) {
          return file;
        }
      }
      throw new IOException("conflicting IDE packet content");
    }
    Files.write(file, expected,
        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    return file;
  }

  private static void validateUnicode(String text) {
    for(int index = 0; index < text.length(); index++) {
      char c = text.charAt(index);
      if(Character.isHighSurrogate(c)) {
        if(++index >= text.length() || !Character.isLowSurrogate(text.charAt(index))) {
          throw new IllegalArgumentException("malformed Unicode in IDE owner identity");
        }
      } else if(Character.isLowSurrogate(c)) {
        throw new IllegalArgumentException("malformed Unicode in IDE owner identity");
      }
    }
  }

  private static String checkedPath(String path) {
    Objects.requireNonNull(path, "projectRelativePath");
    if(path.isEmpty() || path.length() > 2048 || path.startsWith("/") || path.indexOf('\\') >= 0
        || path.indexOf(':') >= 0 || path.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("invalid project-relative delta path");
    }
    for(String segment : path.split("/", -1)) {
      if(segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
        throw new IllegalArgumentException("noncanonical delta path segment");
      }
    }
    for(int i = 0; i < path.length(); i++) {
      char c = path.charAt(i);
      if(Character.isHighSurrogate(c)) {
        if(++i >= path.length() || !Character.isLowSurrogate(path.charAt(i))) {
          throw new IllegalArgumentException("malformed delta Unicode");
        }
      } else if(Character.isLowSurrogate(c)) {
        throw new IllegalArgumentException("malformed delta Unicode");
      }
    }
    return path;
  }
}
