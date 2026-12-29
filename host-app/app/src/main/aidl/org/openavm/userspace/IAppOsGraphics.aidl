// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace;

import android.view.Surface;

// Only session control and input cross Binder. Graphics stay in the native renderer.
interface IAppOsGraphics {
    String start(in Surface window, int width, int height, int hz, int density);
    void rebind(in Surface window);
    String status();
    void send(in int[] events);
}
