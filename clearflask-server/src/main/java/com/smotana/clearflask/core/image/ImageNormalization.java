// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.image;

import com.smotana.clearflask.web.ApiException;
import lombok.Value;

public interface ImageNormalization {

    /**
     * Operations:
     * - Remove EXIF data from image
     * - Max dimensions
     * - Scale down quality
     * - Common format
     *
     * Animated GIFs keep their dimensions.
     */
    Image normalize(String projectId, byte[] imgBytes) throws ApiException;

    /**
     * Normalize image with custom max dimensions. An animated GIF that does not fit is reduced to its first frame.
     */
    Image normalize(String projectId, byte[] imgBytes, double maxWidth, double maxHeight) throws ApiException;

    @Value
    class Image {
        String mediaType;
        byte[] data;
    }
}
