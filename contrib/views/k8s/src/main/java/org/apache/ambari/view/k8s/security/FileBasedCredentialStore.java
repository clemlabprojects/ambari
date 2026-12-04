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

import org.apache.commons.io.IOUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * FileBasedCredentialStore is a CredentialStore implementation that creates and manages
 * a JCEKS (Java Cryptography Extension KeyStore) file on disk.  The key store and its contents are
 * encrypted using the key from the supplied {@link MasterKeyService}.
 * <p/>
 * Most of the work for this implementation is handled by the {@link AbstractCredentialStore}.
 * This class handles the details of the storage location and associated input and output streams.
 */
public class FileBasedCredentialStore extends AbstractCredentialStore {
  private static final Logger LOG = LoggerFactory.getLogger(FileBasedCredentialStore.class);

  /**
   * The directory to use for storing the key store file
   */
  private File keyStoreFile;

  public static final String MASTER_KEYSTORE_FILENAME_DEFAULT = "credentials.jceks";
  /**
   * Constructs a new FileBasedCredentialStore using the specified key store directory
   *
   * @param keyStoreLocation a File pointing to the directory in which to store the key store file; or the file itself
   */
  public FileBasedCredentialStore(File keyStoreLocation) {
    if (keyStoreLocation == null) {
      // If the keyStoreLocation is not set, create the file (using the default filename)  in the
      // current working directory.
      LOG.warn("Writing key store to the current working directory of the running process");
      keyStoreLocation = new File(this.MASTER_KEYSTORE_FILENAME_DEFAULT);
    } else if (keyStoreLocation.isDirectory()) {
      // If the keyStoreLocation is a directory, create the file (using the default filename) in
      // that directory.
      keyStoreLocation = new File(keyStoreLocation, this.MASTER_KEYSTORE_FILENAME_DEFAULT);
    }

    if (keyStoreLocation.exists()) {
      if (!keyStoreLocation.canWrite()) {
        LOG.warn("The destination file is not writable. Failures may occur when writing the key store to disk: {}", keyStoreLocation.getAbsolutePath());
      }
    } else {
      File directory = keyStoreLocation.getParentFile();
      if ((directory != null) && !directory.canWrite()) {
        LOG.warn("The destination directory is not writable. Failures may occur when writing the key store to disk: {}", keyStoreLocation.getAbsolutePath());
      }
    }

    this.keyStoreFile = keyStoreLocation;
  }

  /**
   * Gets the path to this FileBasedCredentialStore's KeyStore file
   *
   * @return a file indicating the path to this FileBasedCredentialStore's KeyStore file
   */
  public File getKeyStorePath() {
    return keyStoreFile;
  }


  /**
   * The key store files already read, by path, each with the state of the file it was read from. Every part of the
   * view opens its own FileBasedCredentialStore and each read of a credential used to read and check the whole file
   * again; the opened store is shared instead until the file changes. Only the opened store is kept: a credential is
   * still decrypted with the master key each time it is read, and no decrypted value is held here.
   */
  private static final ConcurrentMap<String, Opened> OPENED = new ConcurrentHashMap<>();

  private static final class Opened {
    private final String state;
    private final KeyStore keyStore;

    private Opened(String state, KeyStore keyStore) {
      this.state = state;
      this.keyStore = keyStore;
    }
  }

  @Override
  protected void persistCredentialStore(KeyStore keyStore) throws AmbariException {
    try {
      putKeyStore(keyStore, this.keyStoreFile);
    } finally {
      // Written or not, the store in memory is no longer known to be what the file holds.
      OPENED.remove(this.keyStoreFile.getAbsolutePath());
    }
  }


  @Override
  protected KeyStore loadCredentialStore() throws AmbariException {
    String path = this.keyStoreFile.getAbsolutePath();
    String state = stateOf(this.keyStoreFile);
    if (state == null) {
      OPENED.remove(path);
      return getKeyStore(this.keyStoreFile, DEFAULT_STORE_TYPE);
    }
    Opened opened = OPENED.get(path);
    if (opened != null && opened.state.equals(state)) {
      return opened.keyStore;
    }
    KeyStore keyStore = getKeyStore(this.keyStoreFile, DEFAULT_STORE_TYPE);
    // Kept only when the file did not change while it was read.
    if (state.equals(stateOf(this.keyStoreFile))) {
      OPENED.put(path, new Opened(state, keyStore));
    }
    return keyStore;
  }

  /**
   * What tells one content of the key store file from another, and one master key from another: the file's identity,
   * size and modification time (to the precision the file system keeps) and a digest of the master key. Null when
   * there is no file to read or no master key, in which case nothing is shared.
   */
  private String stateOf(File file) {
    MasterKeyService masterKeyService = getMasterKeyService();
    char[] master = masterKeyService == null ? null : masterKeyService.getMasterSecret();
    if (master == null) {
      return null;
    }
    try {
      BasicFileAttributes attributes = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
      if (!attributes.isRegularFile() || attributes.size() == 0) {
        return null;
      }
      byte[] bytes = new String(master).getBytes(StandardCharsets.UTF_8);
      String digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
      Arrays.fill(bytes, (byte) 0);
      return attributes.fileKey() + "|" + attributes.size() + "|" + attributes.lastModifiedTime() + "|" + digest;
    } catch (IOException | java.security.NoSuchAlgorithmException e) {
      return null;
    } finally {
      Arrays.fill(master, '\0');
    }
  }

  /**
   * Reads the key store data from the specified file. If the file does not exist, a new KeyStore
   * will be created.
   *
   * @param keyStoreFile a File pointing to the key store file
   * @param keyStoreType the type of key store data to read (or create)
   * @return the loaded KeyStore
   * @throws AmbariException if the Master Key Service is not set
   * @see AbstractCredentialStore#loadCredentialStore()
   */
  private KeyStore getKeyStore(final File keyStoreFile, String keyStoreType) throws AmbariException {
    KeyStore keyStore;
    FileInputStream inputStream;

    if (keyStoreFile.exists()) {
      if (keyStoreFile.length() > 0) {
        LOG.debug("Reading key store from {}", keyStoreFile.getAbsolutePath());
        try {
          inputStream = new FileInputStream(keyStoreFile);
        } catch (FileNotFoundException e) {
          throw new AmbariException(String.format("Failed to open the key store file: %s", e.getLocalizedMessage()), e);
        }
      } else {
        LOG.debug("The key store file found in {} is empty. Returning new (non-persisted) KeyStore", keyStoreFile.getAbsolutePath());
        inputStream = null;
      }
    } else {
      LOG.debug("Key store file not found in {}. Returning new (non-persisted) KeyStore", keyStoreFile.getAbsolutePath());
      inputStream = null;
    }

    try {
      keyStore = loadKeyStore(inputStream, keyStoreType);
    } finally {
      IOUtils.closeQuietly(inputStream);
    }

    return keyStore;
  }

  /**
   * Writes the specified KeyStore to a file.
   *
   * @param keyStore     the KeyStore to write to a file
   * @param keyStoreFile the File in which to store the KeyStore data
   * @throws AmbariException if an error occurs while writing the KeyStore data
   */
  private void putKeyStore(KeyStore keyStore, File keyStoreFile) throws AmbariException {
    LOG.debug("Writing key store to {}", keyStoreFile.getAbsolutePath());

    FileOutputStream outputStream = null;

    try {
      outputStream = new FileOutputStream(this.keyStoreFile);
      writeKeyStore(keyStore, outputStream);
    } catch (FileNotFoundException e) {
      throw new AmbariException(String.format("Failed to open the key store file: %s", e.getLocalizedMessage()), e);
    } finally {
      IOUtils.closeQuietly(outputStream);
    }
  }
}
