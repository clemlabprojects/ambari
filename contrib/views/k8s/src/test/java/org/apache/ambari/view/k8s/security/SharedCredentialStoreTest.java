/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.ambari.view.k8s.security;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The opened credential store and the master key are read once and shared until their file changes. */
class SharedCredentialStoreTest {

  @TempDir
  Path dir;

  private FileBasedCredentialStore store(String master) {
    FileBasedCredentialStore store = new FileBasedCredentialStore(dir.toFile());
    store.setMasterKeyService(TestMasterKeys.key(master));
    return store;
  }

  private static String value(FileBasedCredentialStore store, String alias) throws Exception {
    Credential credential = store.getCredential(alias);
    return credential == null ? null : new String(credential.toValue());
  }

  @Test
  void aSecondReaderDoesNotReadTheFileAgainWhileItIsUnchanged() throws Exception {
    store("master-key").addCredential("ranger.admin", new GenericKeyCredential("s3cret".toCharArray()));
    File file = new File(dir.toFile(), FileBasedCredentialStore.MASTER_KEYSTORE_FILENAME_DEFAULT);
    assertEquals("s3cret", value(store("master-key"), "ranger.admin"));

    // The same size and modification time with other content: a reader that opened the file again would fail.
    FileTime modified = Files.getLastModifiedTime(file.toPath());
    byte[] original = Files.readAllBytes(file.toPath());
    byte[] garbage = new byte[original.length];
    java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file.toPath(),
        java.nio.file.StandardOpenOption.WRITE);
    try {
      channel.write(java.nio.ByteBuffer.wrap(garbage), 0);
    } finally {
      channel.close();
    }
    Files.setLastModifiedTime(file.toPath(), modified);

    assertEquals("s3cret", value(store("master-key"), "ranger.admin"));

    // Once the file is seen to have changed it is read again, and what it now holds is what counts.
    Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(modified.toMillis() + 5_000));
    assertThrows(Exception.class, () -> value(store("master-key"), "ranger.admin"));
  }

  @Test
  void whatOneReaderWritesIsSeenAtOnceByTheOthers() throws Exception {
    FileBasedCredentialStore first = store("master-key");
    FileBasedCredentialStore second = store("master-key");
    first.addCredential("a", new GenericKeyCredential("one".toCharArray()));
    assertEquals("one", value(second, "a"));

    second.addCredential("b", new GenericKeyCredential("two".toCharArray()));
    assertEquals("two", value(first, "b"));
    assertEquals("one", value(first, "a"));

    first.removeCredential("a");
    assertNull(value(second, "a"));
    assertTrue(second.containsCredential("b"));
  }

  @Test
  void aStoreChangedByAnotherProgramIsReadAgain() throws Exception {
    store("master-key").addCredential("a", new GenericKeyCredential("one".toCharArray()));
    assertEquals("one", value(store("master-key"), "a"));
    File file = new File(dir.toFile(), FileBasedCredentialStore.MASTER_KEYSTORE_FILENAME_DEFAULT);

    // Ambari server writes the same file with classes of its own: built here in another directory and moved in.
    Path elsewhere = Files.createDirectory(dir.resolve("other"));
    FileBasedCredentialStore other = new FileBasedCredentialStore(elsewhere.toFile());
    other.setMasterKeyService(TestMasterKeys.key("master-key"));
    other.addCredential("a", new GenericKeyCredential("changed".toCharArray()));
    Files.move(elsewhere.resolve(FileBasedCredentialStore.MASTER_KEYSTORE_FILENAME_DEFAULT), file.toPath(),
        java.nio.file.StandardCopyOption.REPLACE_EXISTING);

    assertEquals("changed", value(store("master-key"), "a"));
  }

  @Test
  void aReaderWithAnotherMasterKeyGetsNothingFromTheSharedStore() throws Exception {
    store("master-key").addCredential("a", new GenericKeyCredential("one".toCharArray()));
    assertEquals("one", value(store("master-key"), "a"));

    assertThrows(Exception.class, () -> value(store("another-key"), "a"));
    assertEquals("one", value(store("master-key"), "a"));
  }

  @Test
  void theMasterKeyFileIsReadOnceAndAgainWhenItChanges() throws Exception {
    Path keys = Files.createDirectory(dir.resolve("keys"));
    Path master = Files.writeString(keys.resolve("master"), TestMasterKeys.ambariMasterKeyFile("first-key"));

    assertArrayEquals("first-key".toCharArray(), new MasterKeyServiceImpl(master.toFile()).getMasterSecret());
    char[] handedOut = new MasterKeyServiceImpl(master.toFile()).getMasterSecret();
    assertArrayEquals("first-key".toCharArray(), handedOut);
    // A caller that wipes its copy does not wipe the key of the next one.
    java.util.Arrays.fill(handedOut, '\0');
    assertArrayEquals("first-key".toCharArray(), new MasterKeyServiceImpl(master.toFile()).getMasterSecret());

    Files.writeString(master, TestMasterKeys.ambariMasterKeyFile("second-key-longer"));
    MasterKeyServiceImpl changed = new MasterKeyServiceImpl(master.toFile());
    assertNotNull(changed.getMasterSecret());
    assertArrayEquals("second-key-longer".toCharArray(), changed.getMasterSecret());
    assertFalse(java.util.Arrays.equals("first-key".toCharArray(), changed.getMasterSecret()));
  }
}
