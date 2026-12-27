package com.zhenan.lifelogphone;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** 手机本地页面。返回应用时保留日期、页面和回听位置，后台接收仍由用户自行开启。 */
public class MainActivity extends Activity {
    private static final String LOCAL="http://127.0.0.1:8787/";
    private static final Pattern FILE=Pattern.compile("rec_[0-9]{8}_[0-9]{6}\\.m4a");
    private static final Pattern ROUTE=Pattern.compile("#(?:home|studio|loc|seg|sum)(?:\\?date=\\d{4}-\\d{2}-\\d{2})?");
    private static final int OPTIONAL=9001,NOTIFY=9002,NEARBY=9003,ENABLE_BT=9004,LOCPERM=9006,SAVE=9010;
    static volatile boolean showing;
    private AlertDialog deviceDialog;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService files=Executors.newSingleThreadExecutor();
    private WebView web;
    private LinearLayout splash;
    private TextView hint;
    private Button retry;
    private int retries;
    private boolean started,ready,loading,dark;
    private String route="",saving;
    private final Runnable launch=()->{
        if(!started||web==null)return;
        if(ready){
            web.evaluateJavascript("window.dispatchEvent(new Event('lifelog-resume'))",null);
        }else{
            loading=true;web.loadUrl(LOCAL+route);
        }
    };
    private int dp(float n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private boolean allowed(String name){return checkSelfPermission(name)==PackageManager.PERMISSION_GRANTED;}
    private boolean background(){return getSharedPreferences("lifelog",MODE_PRIVATE).getBoolean("bg_receiver",false);}
    private boolean locAll(){return getSharedPreferences("lifelog",MODE_PRIVATE).getBoolean("loc_all",false);}
    private void applyLocAll(boolean on){
        getSharedPreferences("lifelog",MODE_PRIVATE).edit().putBoolean("loc_all",on).apply();
        if(!service(on||background())){
            getSharedPreferences("lifelog",MODE_PRIVATE).edit().putBoolean("loc_all",false).apply();
            notice("设置未生效，请检查系统权限");
            return;
        }
        if(on&&Build.VERSION.SDK_INT>=33&&!allowed(Manifest.permission.POST_NOTIFICATIONS)){
            try{requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},NOTIFY);}
            catch(RuntimeException ignored){}
        }
    }
    private void notice(String text){Toast.makeText(getApplicationContext(),text,Toast.LENGTH_SHORT).show();}
    private boolean service(boolean foreground){
        Intent intent=new Intent(this,PhoneServerService.class).putExtra(PhoneServerService.EXTRA_FG,foreground);
        try{
            if(foreground)startForegroundService(intent);else startService(intent);
            return true;
        }catch(RuntimeException e){return false;}
    }
    private static boolean local(Uri u){
        return u!=null&&"http".equals(u.getScheme())&&u.getPort()==8787&&u.getUserInfo()==null
                &&("127.0.0.1".equals(u.getHost())||"localhost".equals(u.getHost()));
    }
    private boolean trustedPage(){
        if(web==null||!ready||!started)return false;
        String path=web.getUrl();
        if(path==null)return false;
        Uri u=Uri.parse(path);
        return local(u)&&("/".equals(u.getPath())||"/index.html".equals(u.getPath()));
    }
    private final class Host {
        @JavascriptInterface public boolean isBackgroundReceiver(){
            return background() && PhoneServerService.backgroundActive();
        }
        @JavascriptInterface public void connectWatch(){
            main.post(()->{ if(trustedPage())selectWatch(); });
        }
        @JavascriptInterface public void bluetoothSettings(){
            main.post(()->{ if(trustedPage())openBluetooth(); });
        }
        @JavascriptInterface public boolean hasNearby(){
            return Build.VERSION.SDK_INT<31||allowed(Manifest.permission.BLUETOOTH_CONNECT);
        }
        @JavascriptInterface public boolean hasLocation(){
            return allowed(Manifest.permission.ACCESS_FINE_LOCATION)||allowed(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        @JavascriptInterface public void openPermissions(){
            main.post(()->{
                if(!trustedPage())return;
                try{startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));}
                catch(RuntimeException e){notice("请在系统设置中打开应用权限");}
            });
        }
        @JavascriptInterface public void openHotspot(){
            main.post(()->{
                if(!trustedPage())return;
                try {startActivity(new Intent("android.settings.WIFI_TETHERING_SETTINGS"));}
                catch(RuntimeException e){
                    try {startActivity(new Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY));}
                    catch(RuntimeException ignored){notice("请在系统设置中打开个人热点");}
                }
            });
        }
        @JavascriptInterface public void setBackgroundReceiver(boolean on){
            main.post(()->{
                if(!trustedPage())return;
                if(!service(on)){notice("设置未生效，请检查系统权限");return;}
                getSharedPreferences("lifelog",MODE_PRIVATE).edit().putBoolean("bg_receiver",on).apply();
                if(on&&Build.VERSION.SDK_INT>=33&&!allowed(Manifest.permission.POST_NOTIFICATIONS)){
                    try {requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},NOTIFY);}
                    catch(RuntimeException ignored){}
                }
            });
        }
        @JavascriptInterface public boolean isLocAll(){ return locAll(); }
        @JavascriptInterface public void setLocAll(boolean on){
            main.post(()->{
                if(!trustedPage())return;
                if(on&&!new Host().hasLocation()){
                    // 先要位置权限：拒绝了就不开启（楼里没有 GPS，只能靠系统的网络定位）
                    try{requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION},LOCPERM);}
                    catch(RuntimeException e){notice("请在系统设置中允许位置权限");}
                    return;
                }
                applyLocAll(on);
            });
        }
        @JavascriptInterface public void saveRecording(String name){
            if(name!=null&&FILE.matcher(name).matches())main.post(()->saveDialog(name));
        }
    }
    private void openBluetooth(){
        try{startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));}
        catch(RuntimeException e){notice("请在手机系统设置中打开蓝牙");}
    }
    // 仅在用户点“连接手表”后显示系统中已经配对的设备。名称和地址不传入网页或局域网。
    private void selectWatch(){
        if(!started || isFinishing() || isDestroyed() || (deviceDialog!=null && deviceDialog.isShowing()))return;
        try{
            if(Build.VERSION.SDK_INT>=31 && !allowed(Manifest.permission.BLUETOOTH_CONNECT)){
                requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT},NEARBY);
                return;
            }
            BluetoothAdapter bt=BluetoothAdapter.getDefaultAdapter();
            if(bt==null){notice("本机没有可用蓝牙，请改用热点");return;}
            if(!bt.isEnabled()){
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),ENABLE_BT);
                return;
            }
            String last=getSharedPreferences("lifelog",MODE_PRIVATE).getString("bt_watch","");
            ArrayList<BluetoothDevice> paired=new ArrayList<>();
            boolean hasLE=false;
            for(BluetoothDevice device:bt.getBondedDevices()){
                if(device.getBondState()!=BluetoothDevice.BOND_BONDED)continue;
                if(device.getType()==BluetoothDevice.DEVICE_TYPE_LE){hasLE=true;continue;}
                if(last.equalsIgnoreCase(device.getAddress()))paired.add(0,device);else paired.add(device);
            }
            AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle("选择已配对的手表")
                .setNegativeButton("取消",null).setNeutralButton("蓝牙设置",(d,i)->openBluetooth());
            if(paired.isEmpty()){
                dialog.setMessage(hasLE?"仅检测到低功耗蓝牙设备。请确认手表的经典蓝牙配对，或使用手机热点。"
                        :"请先在系统蓝牙中确认手表已配对，然后回到这里连接。");
            }else{
                String[] labels=new String[paired.size()];
                for(int i=0;i<labels.length;i++){
                    BluetoothDevice device=paired.get(i);
                    String name=device.getName();
                    if(name==null||name.trim().isEmpty())name="已配对设备 "+(i+1);
                    labels[i]=name+(last.equalsIgnoreCase(device.getAddress())?"  ·  上次使用":"");
                }
                dialog.setItems(labels,(d,i)->{
                    if(!trustedPage())return;
                    if(PhoneServerService.connectWatch(paired.get(i).getAddress())){
                        web.evaluateJavascript("window.dispatchEvent(new Event('lifelog-connect'))",null);
                    }else notice("接收服务尚未就绪，请稍后重试");
                });
            }
            deviceDialog=dialog.show();
        }catch(SecurityException e){new Host().openPermissions();}
        catch(RuntimeException e){notice("无法读取已配对的设备，请检查蓝牙设置");}
    }
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        dark=(getResources().getConfiguration().uiMode&Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES;
        if(saved!=null){
            String s=saved.getString("route","");
            if(ROUTE.matcher(s).matches())route=s;
            saving=saved.getString("saving");
        }
        int surface=dark?0xFF1C212B:0xFFFFFFFF;
        int paper=dark?0xFF12151B:0xFFF5F7FB;
        getWindow().setStatusBarColor(surface);
        getWindow().setNavigationBarColor(surface);
        getWindow().setNavigationBarContrastEnforced(false);
        FrameLayout root=new FrameLayout(this);
        root.setBackgroundColor(paper);setContentView(root);
        WindowInsetsController bars=getWindow().getInsetsController();
        int lights=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if(bars!=null)bars.setSystemBarsAppearance(dark?0:lights,lights);
        web=new WebView(this);web.setBackgroundColor(paper);
        WebSettings settings=web.getSettings();
        settings.setJavaScriptEnabled(true);settings.setDomStorageEnabled(true);
        settings.setAllowContentAccess(false);settings.setAllowFileAccess(false);
        settings.setSupportZoom(false);settings.setTextZoom(100);
        // 播放由页面上的用户操作启动。跨文件连续播放也需要允许同一音源继续加载。
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        web.addJavascriptInterface(new Host(),"AndroidHost");
        web.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){
                Uri uri=request.getUrl();
                if(!request.isForMainFrame())return true;
                if(local(uri)&&("/".equals(uri.getPath())||"/index.html".equals(uri.getPath())))return false;
                if(local(uri)&&uri.getPath()!=null&&uri.getPath().startsWith("/audio/")){
                    saveDialog(uri.getLastPathSegment());return true;
                }
                if(request.hasGesture()&&("http".equals(uri.getScheme())||"https".equals(uri.getScheme()))){
                    try {startActivity(new Intent(Intent.ACTION_VIEW,uri));}
                    catch(RuntimeException e){notice("无法打开链接");}
                }
                return true;
            }
            @Override public void onReceivedError(WebView view,WebResourceRequest request,WebResourceError error){
                if(request.isForMainFrame())failedLoad();
            }
            @Override public void onReceivedHttpError(WebView view,WebResourceRequest request,WebResourceResponse response){
                if(request.isForMainFrame()&&response.getStatusCode()>=400)failedLoad();
            }
            @Override public void onPageFinished(WebView view,String url){
                if(!loading||!local(Uri.parse(url)))return;
                view.evaluateJavascript("!!document.getElementById('page-home')",value->{
                    if(!loading||web==null)return;
                    if(!"true".equals(value)){failedLoad();return;}
                    ready=true;loading=false;retries=0;
                    main.removeCallbacks(launch);
                    splash.animate().alpha(0).setDuration(170).withEndAction(()->splash.setVisibility(View.GONE)).start();
                });
            }
            @Override public void doUpdateVisitedHistory(WebView view,String url,boolean reload){
                if(url!=null&&url.startsWith(LOCAL)){
                    String hash=url.substring(LOCAL.length());
                    if(ROUTE.matcher(hash).matches())route=hash;
                }
            }
        });
        web.setDownloadListener((url,ua,disposition,mime,bytes)->{
            Uri uri=Uri.parse(url);
            if(local(uri)&&uri.getPath()!=null&&uri.getPath().startsWith("/audio/"))saveDialog(uri.getLastPathSegment());
            else notice("暂时不能保存此文件");
        });
        root.addView(web,new FrameLayout.LayoutParams(-1,-1));
        buildSplash(root,paper);
        // 首次提示对蓝牙和位置的可选授权，拒绝后可从“设备与同步”进入系统设置。
        if(!getSharedPreferences("lifelog",MODE_PRIVATE).getBoolean("asked_optional",false)){
            ArrayList<String> permissions=new ArrayList<>();
            if(!new Host().hasLocation()){
                permissions.add(Manifest.permission.ACCESS_FINE_LOCATION);permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            }
            if(!new Host().hasNearby())permissions.add(Manifest.permission.BLUETOOTH_CONNECT);
            if(!permissions.isEmpty()){
                try{requestPermissions(permissions.toArray(new String[0]),OPTIONAL);}catch(RuntimeException ignored){}
            }
            getSharedPreferences("lifelog",MODE_PRIVATE).edit().putBoolean("asked_optional",true).apply();
        }
    }
    private void buildSplash(FrameLayout root,int color){
        splash=new LinearLayout(this);splash.setOrientation(LinearLayout.VERTICAL);
        splash.setGravity(Gravity.CENTER);splash.setBackgroundColor(color);splash.setClickable(true);
        splash.setPadding(dp(24),0,dp(24),dp(52));
        ImageView icon=new ImageView(this);icon.setImageResource(R.mipmap.ic_launcher);
        GradientDrawable logo=new GradientDrawable();
        logo.setColor(getColor(R.color.ic_bg));logo.setCornerRadius(dp(20));
        icon.setBackground(logo);icon.setClipToOutline(true);
        splash.addView(icon,new LinearLayout.LayoutParams(dp(76),dp(76)));
        TextView title=new TextView(this);
        title.setText("行程记录");title.setTextSize(23);title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);title.setTextColor(dark?0xFFF1F4FB:0xFF182136);
        title.setPadding(0,dp(17),0,dp(7));splash.addView(title);
        hint=new TextView(this);hint.setText("正在打开本机记录…");hint.setTextSize(14);
        hint.setGravity(Gravity.CENTER);hint.setTextColor(dark?0xFFBAC5D7:0xFF536076);
        splash.addView(hint);
        retry=new Button(this);retry.setText("重新连接");retry.setTextColor(0xFFFFFFFF);
        retry.setTextSize(15);retry.setVisibility(View.GONE);
        GradientDrawable fill=new GradientDrawable();fill.setColor(0xFF215FEA);fill.setCornerRadius(dp(12));retry.setBackground(fill);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(dp(132),dp(46));lp.topMargin=dp(19);splash.addView(retry,lp);
        retry.setOnClickListener(v->{retry.setVisibility(View.GONE);hint.setText("正在重新连接…");retries=0;connect();});
        root.addView(splash,new FrameLayout.LayoutParams(-1,-1));
    }
    private void failedLoad(){
        if(!loading)return;
        ready=loading=false;
        if(!started)return;
        main.removeCallbacks(launch);
        if(++retries<=10){
            if(retries==3)hint.setText("正在等待本机接收服务…");
            main.postDelayed(launch,Math.min(900,220+85L*retries));
        }else {
            hint.setText("手机接收服务未能启动。请检查是否有其他应用占用 8787 端口。");
            retry.setVisibility(View.VISIBLE);
        }
    }
    private void connect(){
        boolean ok=service(background());
        if(!ok)notice("手机接收服务启动失败，请检查权限");
        main.removeCallbacks(launch);main.postDelayed(launch,ready?270:100);
    }
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results){
        super.onRequestPermissionsResult(code,permissions,results);
        if(code==OPTIONAL&&started)service(background());
        if(code==LOCPERM){
            boolean ok=false;
            for(int r:results)if(r==PackageManager.PERMISSION_GRANTED)ok=true;
            if(ok)applyLocAll(true);
            else notice("需要允许位置权限，才能记录全天位置");
            return;
        }
        if(code==NEARBY){
            if(new Host().hasNearby()){
                if(started && background())service(true);
                PhoneServerService.retryBluetooth();
                main.postDelayed(this::selectWatch,350);
            }else if(Build.VERSION.SDK_INT>=31 && !shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)){
                new Host().openPermissions();
            }else notice("需要允许附近的设备，才能连接手表");
        }
        if(code==NOTIFY&&results.length>0&&results[0]!=PackageManager.PERMISSION_GRANTED)
            notice("已关闭通知，可在应用内调整后台接收");
    }
    @Override protected void onSaveInstanceState(Bundle out){
        out.putString("route",route);out.putString("saving",saving);super.onSaveInstanceState(out);
    }
    @Override protected void onStart(){super.onStart();showing=started=true;connect();}
    @Override protected void onStop(){
        showing=started=false;main.removeCallbacks(launch);
        if(!background()&&!locAll())stopService(new Intent(this,PhoneServerService.class));
        super.onStop();
    }
    @Override protected void onResume(){
        super.onResume();
        if(web!=null)web.onResume();
        // 系统权限弹窗可能仅触发 pause/resume，没有经过 stop/start。
        if(ready&&started){
            main.removeCallbacks(launch);
            main.postDelayed(launch,240);
        }
    }
    @Override protected void onPause(){
        if(web!=null){
            if(ready)web.evaluateJavascript("window.dispatchEvent(new Event('lifelog-pause'))",null);
            web.onPause();
        }
        super.onPause();
    }
    @Override protected void onDestroy(){
        if(deviceDialog!=null)deviceDialog.dismiss();
        main.removeCallbacksAndMessages(null);files.shutdown();
        if(web!=null){
            web.stopLoading();web.removeJavascriptInterface("AndroidHost");
            ((FrameLayout)web.getParent()).removeView(web);
            web.destroy();web=null;
        }
        super.onDestroy();
    }
    @Override public void onBackPressed(){
        if(!ready||web==null){super.onBackPressed();return;}
        web.evaluateJavascript("!!(window.lifelogBack && window.lifelogBack())",result->{
            if(web==null||!started||"true".equals(result))return;
            if(web.canGoBack())web.goBack();else MainActivity.super.onBackPressed();
        });
    }
    private void saveDialog(String name){
        if(name==null||!FILE.matcher(name).matches()||!trustedPage()||saving!=null)return;
        saving=name;
        Intent chooser=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("audio/mp4").putExtra(Intent.EXTRA_TITLE,name);
        try {startActivityForResult(chooser,SAVE);}
        catch(RuntimeException e){saving=null;notice("请先启用系统文件管理器");}
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==ENABLE_BT){
            if(result==RESULT_OK){
                PhoneServerService.retryBluetooth();
                main.postDelayed(this::selectWatch,500);
            }
            return;
        }
        if(request!=SAVE)return;
        String name=saving;saving=null;
        Uri to=data==null?null:data.getData();
        if(result!=RESULT_OK||to==null||!"content".equals(to.getScheme())||name==null||!FILE.matcher(name).matches())return;
        files.execute(()->exportFile(name,to));
    }
    private void exportFile(String name,Uri target){
        File base=getExternalFilesDir(null);
        File file=new File(new File(base!=null?base:getFilesDir(),"audio"),name);
        HttpURLConnection mac=null;
        try {
            InputStream source;
            long size;
            if(file.isFile()){
                source=new FileInputStream(file);size=file.length();
            }else{
                mac=(HttpURLConnection)new URL(PhoneServerService.MAC+"/audio/"+name).openConnection();
                mac.setInstanceFollowRedirects(false);mac.setConnectTimeout(4000);mac.setReadTimeout(30000);
                if(mac.getResponseCode()!=200)throw new java.io.IOException("unavailable");
                size=mac.getContentLengthLong();source=mac.getInputStream();
            }
            try(InputStream in=source;OutputStream out=getContentResolver().openOutputStream(target,"w")){
                if(out==null)throw new java.io.IOException("no target");
                byte[] b=new byte[32768];long total=0;int n;
                while((n=in.read(b))!=-1){out.write(b,0,n);total+=n;}
                if(total==0||(size>0&&size!=total))throw new java.io.IOException("incomplete");
                out.flush();
            }
            main.post(()->notice("录音已保存"));
        }catch(Exception e){main.post(()->notice("未能完整保存，请检查可用空间和 Mac 连接"));}
        finally {if(mac!=null)mac.disconnect();}
    }
}
