// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.smotana.clearflask.proto.EncryptedData;

public interface ServerSecret {

    EncryptedData encryptBytes(byte[] plainText);

    String encryptString(String plainText);

    /** Same text always results in the same value, which reveals that two values are equal. */
    String encryptStringDeterministic(String plainText);

    byte[] decryptBytes(EncryptedData encryptedData);

    String decryptString(String encryptedData);

    /** Always the same for the same text, and cannot be computed or verified without the key. */
    String mac(String text);
}
