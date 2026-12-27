package com.zhenan.lifelogphone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 手机开机后自动把接收服务拉起来（HyperOS 需在系统设置里允许本应用「自启动」）。 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        try {
            ctx.startForegroundService(new Intent(ctx, PhoneServerService.class));
            Log.i(PhoneServerService.TAG, "boot receiver -> start phone receiver");
        } catch (Exception e) {
            Log.w(PhoneServerService.TAG, "boot start failed " + e);
        }
    }
}
