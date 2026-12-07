// SPDX-License-Identifier: Apache-2.0

package com.android.server.app;

import android.annotation.Nullable;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;

/** Default product variant. */
final class AthensGameWlanSnapshotController {
    @Nullable
    static AthensGameWlanSnapshotController create(Context context, Handler handler,
            AthensStockGameSelection selection) {
        return null;
    }

    @Nullable
    Bundle getSnapshot(String packageName, int leafTaskId, int userId, int callerPid, int callerUid) {
        return null;
    }
}
