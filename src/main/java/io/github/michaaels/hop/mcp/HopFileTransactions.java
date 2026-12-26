package io.github.michaaels.hop.mcp;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Writes project files for the native mutators: protected backup, atomic replacement, native
 * reload, recovery and hash-checked rollback. Definitions and metadata share one store and its
 * limits.
 */
final class HopFileTransactions {
  static final int MAX_TRANSACTIONS = 100;
  static final long MAX_BACKUP_BYTES = 32L * 1024 * 1024;
  static final Duration TRANSACTION_TTL = Duration.ofHours(1);
  private static final int MAX_BACKUP_SCAN_ENTRIES = 1_000;
  private static final String BACKUP_FILE_NAME = "definition.backup";

  /** Loads a written file through Hop, so that one Hop cannot read is never left behind. */
  @FunctionalInterface
  interface NativeReload {
    void check(Path target) throws Exception;
  }

  /** Told about every change to a file, also when a failed write was undone. */
  @FunctionalInterface
  interface ChangeListener {
    void changed(Path target);
  }

  /**
   * One file to write.
   *
   * @param noun what the file holds, for messages: definition or metadata
   * @param previous the content it replaces, or null when the file is new
   */
  record Write(
      String relative,
      String kind,
      String noun,
      Path target,
      byte[] previous,
      byte[] next,
      NativeReload reload,
      ChangeListener listener) {
    private boolean existed() {
      return previous != null;
    }

    private String previousSha256() throws IOException {
      return ProjectFiles.sha256(previous == null ? new byte[0] : previous);
    }
  }

  record Receipt(String id, boolean backedUp, boolean atomicReplaceUsed, Instant expiresAt) {}

  record Restored(
      Write write, String replacedSha256, String restoredSha256, boolean atomicReplaceUsed) {}

  private static final class Transaction {
    private final String id;
    private final Write write;
    private final Path backup;
    private final Instant expiresAt;

    private Transaction(String id, Write write, Path backup, Instant expiresAt) {
      this.id = id;
      this.write = write;
      this.backup = backup;
      this.expiresAt = expiresAt;
    }
  }

  private record BackupUsage(int directories, long bytes) {}

  private final ProjectFiles files;
  private final Map<String, Transaction> transactions = new LinkedHashMap<>();

  HopFileTransactions(ProjectFiles files) {
    this.files = files;
  }

  synchronized Receipt commit(Write write) throws Exception {
    Instant createdAt = Instant.now();
    expireTransactions(createdAt);
    if (transactions.size() >= MAX_TRANSACTIONS) {
      throw new IOException(
          "Mutation transaction limit reached; retry after a transaction expires");
    }
    BackupUsage backupUsage = inspectBackupStore(createdAt);
    if (write.existed() && backupUsage.bytes() > MAX_BACKUP_BYTES - write.previous().length) {
      throw new IOException("Mutation backup storage byte limit reached");
    }
    if (write.existed() && backupUsage.directories() >= MAX_TRANSACTIONS) {
      throw new IOException("Mutation backup storage transaction limit reached");
    }

    String id = UUID.randomUUID().toString();
    Path backup = write.existed() ? createBackup(id, write.previous()) : null;
    boolean atomicReplaceUsed;
    boolean written = false;
    try {
      atomicReplaceUsed = replace(write, write.previousSha256());
      written = true;
      write.reload().check(write.target());
      write.listener().changed(write.target());
    } catch (Exception writeFailure) {
      try {
        if (written) undoFailedWrite(write, backup, id);
        if (backup != null) deleteBackupDirectory(id);
      } catch (Exception recoveryFailure) {
        writeFailure.addSuppressed(recoveryFailure);
      }
      if (!written) throw writeFailure;
      throw new IOException(
          "Native validation failed after write; recovery was attempted", writeFailure);
    }

    Instant expiresAt = createdAt.plus(TRANSACTION_TTL);
    transactions.put(id, new Transaction(id, write, backup, expiresAt));
    return new Receipt(id, backup != null, atomicReplaceUsed, expiresAt);
  }

  /** The write of a transaction that can still be rolled back. */
  synchronized Write require(String id) {
    return transaction(id).write;
  }

  synchronized boolean holds(String id) {
    expireTransactions(Instant.now());
    return id != null && transactions.containsKey(id);
  }

  synchronized Restored rollback(String id, String expectedSha256) throws Exception {
    Transaction transaction = transaction(id);
    Write write = transaction.write;
    Path target = write.target();
    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
      throw new IOException("Mutated " + write.noun() + " is missing or no longer a regular file");
    }
    byte[] current = files.readBytes(target);
    String currentHash = ProjectFiles.sha256(current);
    if (expectedSha256 == null
        || expectedSha256.isBlank()
        || !expectedSha256.equalsIgnoreCase(currentHash)) {
      throw McpException.precondition(
          "ROLLBACK_STALE_SHA256",
          capitalized(write.noun())
              + " changed after the mutation; refresh its SHA-256 before rollback.",
          true);
    }

    boolean atomicReplaceUsed = false;
    if (write.existed()) {
      if (transaction.backup == null || !isSafeBackupFile(id, transaction.backup)) {
        throw new IOException("Mutation backup is unavailable");
      }
      byte[] original = files.readBytes(transaction.backup);
      if (!write.previousSha256().equals(ProjectFiles.sha256(original))) {
        throw new IOException("Mutation backup integrity check failed");
      }
      atomicReplaceUsed = replaceExisting(write, original, currentHash);
      try {
        write.reload().check(target);
        write.listener().changed(target);
      } catch (Exception rollbackFailure) {
        try {
          atomicReplace(target, current);
          write.reload().check(target);
          write.listener().changed(target);
        } catch (Exception recoveryFailure) {
          rollbackFailure.addSuppressed(recoveryFailure);
        }
        throw rollbackFailure;
      }
    } else {
      requireCurrentSnapshot(write, currentHash);
      Files.delete(target);
      write.listener().changed(target);
    }

    transactions.remove(id);
    if (transaction.backup != null) {
      try {
        deleteBackupDirectory(id);
      } catch (IOException ignored) {
        // A completed rollback must remain successful if only backup cleanup failed.
      }
    }
    return new Restored(write, currentHash, write.previousSha256(), atomicReplaceUsed);
  }

  private Transaction transaction(String id) {
    expireTransactions(Instant.now());
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("transaction_id is required");
    }
    Transaction transaction = transactions.get(id);
    if (transaction == null) {
      throw new IllegalArgumentException("Unknown or already rolled back mutation transaction");
    }
    return transaction;
  }

  private static boolean replace(Write write, String previousSha256) throws IOException {
    if (write.existed()) return replaceExisting(write, write.next(), previousSha256);
    Path temporary = temporary(write.target(), write.next());
    try {
      Files.move(temporary, write.target());
      return false;
    } catch (FileAlreadyExistsException conflict) {
      throw McpException.conflict(
          write.noun().toUpperCase(Locale.ROOT) + "_ALREADY_EXISTS",
          "A " + write.noun() + " file already exists at the target.");
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  /** Refuses a file that changed since it was read, checked as late as possible. */
  private static boolean replaceExisting(Write write, byte[] content, String expectedSha256)
      throws IOException {
    Path temporary = temporary(write.target(), content);
    try {
      requireCurrentSnapshot(write, expectedSha256);
      return move(temporary, write.target());
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static boolean atomicReplace(Path target, byte[] content) throws IOException {
    Path temporary = temporary(target, content);
    try {
      return move(temporary, target);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  private static Path temporary(Path target, byte[] content) throws IOException {
    Path temporary =
        Files.createTempFile(target.getParent(), "." + target.getFileName() + ".mcp-", ".tmp");
    try {
      Files.write(temporary, content, StandardOpenOption.TRUNCATE_EXISTING);
      return temporary;
    } catch (IOException failure) {
      Files.deleteIfExists(temporary);
      throw failure;
    }
  }

  private static void requireCurrentSnapshot(Write write, String expected) throws IOException {
    if (!expected.equals(ProjectFiles.sha256(readSnapshot(write)))) {
      throw McpException.precondition(
          "STALE_SHA256",
          capitalized(write.noun()) + " changed before saving. Refresh it and retry.",
          true);
    }
  }

  private static byte[] readSnapshot(Write write) throws IOException {
    try (var input = Files.newInputStream(write.target(), LinkOption.NOFOLLOW_LINKS)) {
      return input.readNBytes((int) ProjectFiles.MAX_READ_BYTES + 1);
    } catch (java.nio.file.NoSuchFileException missing) {
      throw McpException.precondition(
          "STALE_SHA256", capitalized(write.noun()) + " disappeared before saving.", true);
    }
  }

  private static String capitalized(String noun) {
    return Character.toUpperCase(noun.charAt(0)) + noun.substring(1);
  }

  private static boolean move(Path source, Path target) throws IOException {
    try {
      Files.move(
          source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      return true;
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
      return false;
    }
  }

  private void undoFailedWrite(Write write, Path backup, String id) throws IOException {
    try {
      if (!write.existed()) {
        Files.deleteIfExists(write.target());
      } else if (backup != null && isSafeBackupFile(id, backup)) {
        byte[] original = files.readBytes(backup);
        if (!write.previousSha256().equals(ProjectFiles.sha256(original))) {
          throw new IOException("Mutation backup integrity check failed during recovery");
        }
        atomicReplace(write.target(), original);
      } else {
        throw new IOException("Mutation backup is unavailable during recovery");
      }
    } finally {
      write.listener().changed(write.target());
    }
  }

  private void expireTransactions(Instant now) {
    var iterator = transactions.values().iterator();
    while (iterator.hasNext()) {
      Transaction transaction = iterator.next();
      if (now.isBefore(transaction.expiresAt)) continue;
      if (transaction.backup != null) {
        try {
          deleteBackupDirectory(transaction.id);
        } catch (IOException ignored) {
          // Expired transactions are no longer rollback-capable; leave unsafe state untouched.
        }
      }
      iterator.remove();
    }
  }

  private Path createBackup(String id, byte[] previous) throws IOException {
    Path directory = ensureBackupRoot().resolve(id);
    try {
      Files.createDirectory(directory);
    } catch (FileAlreadyExistsException e) {
      throw new IOException("Mutation backup transaction directory already exists", e);
    }
    Path backup = directory.resolve(BACKUP_FILE_NAME);
    try {
      Files.write(backup, previous, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      return backup;
    } catch (IOException failure) {
      try {
        deleteBackupDirectory(id);
      } catch (IOException cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      }
      throw failure;
    }
  }

  private BackupUsage inspectBackupStore(Instant now) throws IOException {
    Path root = backupRootIfPresent();
    if (root == null) return new BackupUsage(0, 0);
    int directories = 0;
    long bytes = 0;
    int scanned = 0;
    List<String> expiredDirectories = new ArrayList<>();
    try (Stream<Path> entries = Files.list(root)) {
      for (Path directory : (Iterable<Path>) entries::iterator) {
        if (++scanned > MAX_BACKUP_SCAN_ENTRIES) {
          throw new IOException("Mutation backup storage scan limit reached");
        }
        String id = directory.getFileName().toString();
        if (!isTransactionId(id) || !isSafeDirectory(directory)) {
          throw new IOException("Mutation backup storage contains malformed state");
        }
        Path backup = directory.resolve(BACKUP_FILE_NAME);
        int childCount = 0;
        try (Stream<Path> children = Files.list(directory)) {
          for (Path child : (Iterable<Path>) children::iterator) {
            if (++childCount > 1
                || !child.getFileName().toString().equals(BACKUP_FILE_NAME)
                || Files.isSymbolicLink(child)
                || !Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
              throw new IOException("Mutation backup storage contains malformed state");
            }
          }
        }
        if (childCount == 1) {
          long size = Files.size(backup);
          if (size > ProjectFiles.MAX_READ_BYTES) {
            throw new IOException("Mutation backup storage contains an oversized backup");
          }
          bytes = Math.addExact(bytes, size);
        }

        Transaction transaction = transactions.get(id);
        if (transaction != null && (transaction.backup == null || childCount != 1)) {
          throw new IOException("Mutation backup storage contains malformed state");
        }
        boolean active = transaction != null && now.isBefore(transaction.expiresAt);
        boolean expired =
            !now.isBefore(
                Files.getLastModifiedTime(directory, LinkOption.NOFOLLOW_LINKS)
                    .toInstant()
                    .plus(TRANSACTION_TTL));
        if (expired && !active) {
          expiredDirectories.add(id);
          if (childCount == 1) bytes -= Files.size(backup);
          continue;
        }
        directories++;
      }
    } catch (ArithmeticException e) {
      throw new IOException("Mutation backup storage byte count overflowed", e);
    }
    for (String id : expiredDirectories) deleteBackupDirectory(id);
    if (directories > MAX_TRANSACTIONS || bytes > MAX_BACKUP_BYTES) {
      throw new IOException("Mutation backup storage limit exceeded");
    }
    return new BackupUsage(directories, bytes);
  }

  private Path ensureBackupRoot() throws IOException {
    Path control = files.root().resolve(HopLiveUiEventBroker.CONTROL_DIRECTORY);
    ensureDirectory(control);
    Path backups = control.resolve("backups");
    ensureDirectory(backups);
    return backups;
  }

  private Path backupRootIfPresent() throws IOException {
    Path control = files.root().resolve(HopLiveUiEventBroker.CONTROL_DIRECTORY);
    if (!Files.exists(control, LinkOption.NOFOLLOW_LINKS)) return null;
    requireSafeDirectory(control);
    Path backups = control.resolve("backups");
    if (!Files.exists(backups, LinkOption.NOFOLLOW_LINKS)) return null;
    requireSafeDirectory(backups);
    return backups;
  }

  private static void ensureDirectory(Path directory) throws IOException {
    if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
      try {
        Files.createDirectory(directory);
      } catch (FileAlreadyExistsException ignored) {
        // Validate the concurrently created entry below.
      }
    }
    requireSafeDirectory(directory);
  }

  private static void requireSafeDirectory(Path directory) throws IOException {
    if (!isSafeDirectory(directory)) {
      throw new IOException("Mutation backup storage path is not a safe directory");
    }
  }

  private static boolean isSafeDirectory(Path directory) throws IOException {
    var attrs =
        Files.readAttributes(
            directory,
            java.nio.file.attribute.BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
    return attrs.isDirectory() && !attrs.isSymbolicLink() && !attrs.isOther();
  }

  private boolean isSafeBackupFile(String id, Path backup) throws IOException {
    if (!isTransactionId(id)) return false;
    Path root = backupRootIfPresent();
    if (root == null) return false;
    Path directory = root.resolve(id);
    return isSafeDirectory(directory)
        && backup.equals(directory.resolve(BACKUP_FILE_NAME))
        && !Files.isSymbolicLink(backup)
        && Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS);
  }

  private void deleteBackupDirectory(String id) throws IOException {
    if (!isTransactionId(id)) throw new IOException("Invalid mutation transaction id");
    Path root = backupRootIfPresent();
    if (root == null) return;
    Path directory = root.resolve(id);
    if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return;
    if (!isSafeDirectory(directory)) {
      throw new IOException("Mutation backup transaction directory is unsafe");
    }
    List<Path> childrenToDelete = new ArrayList<>();
    try (Stream<Path> children = Files.list(directory)) {
      for (Path child : (Iterable<Path>) children::iterator) {
        if (!child.getFileName().toString().equals(BACKUP_FILE_NAME)
            || Files.isSymbolicLink(child)
            || !Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
          throw new IOException("Mutation backup transaction directory is malformed");
        }
        childrenToDelete.add(child);
      }
    }
    for (Path child : childrenToDelete) Files.delete(child);
    Files.deleteIfExists(directory);
  }

  private static boolean isTransactionId(String value) {
    try {
      return UUID.fromString(value).toString().equals(value);
    } catch (RuntimeException e) {
      return false;
    }
  }
}
