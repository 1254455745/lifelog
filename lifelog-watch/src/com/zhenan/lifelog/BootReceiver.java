package com.zhenan.lifelog;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 开机 / 应用更新后自动把服务拉起来进入「待命」（不录音、不定位）：
 * 这样手表重启后不用手动点开 App，手机也能直接远程开始录音或同步。
 * 若系统不允许后台拉起（Android 14 对麦克风类型前台服务的限制），静默失败，下次手动打开 App 即可。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        try {
            Intent i = new Intent(ctx, RecService.class).setAction(RecService.ACTION_BOOT);
            ctx.startForegroundService(i);
            Log.i(RecService.TAG, "boot receiver -> start standby (" + (intent == null ? "?" : intent.getAction()) + ")");
        } catch (Exception e) {
            Log.w(RecService.TAG, "boot receiver start failed: " + e);
        }
    }
}
