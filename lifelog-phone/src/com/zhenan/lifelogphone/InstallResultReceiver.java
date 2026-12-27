package com.zhenan.lifelogphone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;
import android.widget.Toast;

/** 接收 PackageInstaller 的安装结果；STATUS_PENDING_USER_ACTION 时要拉起系统确认界面。 */
public class InstallResultReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        Log.i("LifeLogPhone", "install result status=" + status + " msg=" + msg);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { ctx.startActivity(confirm); } catch (Exception e) { Log.w("LifeLogPhone", "launch confirm " + e); }
            }
        } else if (status != PackageInstaller.STATUS_SUCCESS) {
            try { Toast.makeText(ctx, "安装未完成：" + (msg == null ? ("状态 " + status) : msg), Toast.LENGTH_LONG).show(); } catch (Exception ignored) { }
        }
    }
}
