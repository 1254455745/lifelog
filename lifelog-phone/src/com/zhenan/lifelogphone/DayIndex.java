package com.zhenan.lifelogphone;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** 日期页的本地数据。仅检查该天的媒体头，不解码整段，不改变接收和补传队列。 */
final class DayIndex {
    interface Seconds { double read(File file) throws Exception; }
    private final Seconds reader;
    private final Map<String,Double> duration=new LinkedHashMap<String,Double>(256,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<String,Double> e){return size()>512;}
    };
    DayIndex(Seconds reader){this.reader=reader;}
    private synchronized double seconds(File f){
        String key=f.getName()+"_"+f.length()+"_"+f.lastModified();
        Double known=duration.get(key);
        if(known!=null)return known;
        try{
            double d=reader.read(f);
            if(d>0&&Double.isFinite(d)){duration.put(key,d);return d;}
        }catch(Exception ignored){}
        return f.length()/4000.0;
    }
    static String dateOf(String name){
        return name.substring(4,8)+"-"+name.substring(8,10)+"-"+name.substring(10,12);
    }
    JSONObject forDate(String date, File audio, File loc, List<String> files, JSONObject mac) throws Exception{
        SimpleDateFormat iso=new SimpleDateFormat("yyyy-MM-dd",Locale.US);
        iso.setLenient(false);
        Date start=iso.parse(date);
        if(start==null||!date.equals(iso.format(start)))throw new IllegalArgumentException("无效日期");
        Calendar c=Calendar.getInstance();c.setTime(start);c.add(Calendar.DAY_OF_MONTH,1);
        long from=start.getTime(),to=c.getTimeInMillis();
        boolean online=mac!=null&&mac.optBoolean("ok")&&date.equals(mac.optString("date"));
        JSONObject out=online?mac:new JSONObject();
        Map<String,JSONObject> clips=new TreeMap<>();
        JSONArray macFiles=out.optJSONArray("segs");
        if(macFiles!=null)for(int i=0;i<macFiles.length();i++){
            JSONObject clip=macFiles.optJSONObject(i);if(clip==null)continue;
            String name=clip.optString("name");
            if(!name.matches("rec_[0-9]{8}_[0-9]{6}\\.m4a")||!dateOf(name).equals(date))continue;
            clip.put("has_mac",true);clip.put("has_phone",false);
            clips.put(name,clip);
        }
        String prefix="rec_"+date.replace("-","")+"_";
        SimpleDateFormat clock=new SimpleDateFormat("yyyyMMdd_HHmmss",Locale.US);
        clock.setLenient(false);
        for(String name:files){
            if(!name.startsWith(prefix))continue;
            File f=new File(audio,name);
            if(!f.isFile()||f.length()<1024)continue;
            JSONObject clip=clips.get(name);
            if(clip==null){
                long ts;
                try{ts=clock.parse(name.substring(4,19)).getTime();}catch(Exception ignored){continue;}
                clip=new JSONObject().put("name",name).put("ts",ts).put("dur",seconds(f))
                        .put("size",f.length()).put("has_mac",false);
                clips.put(name,clip);
            }
            clip.put("has_phone",true);
        }
        Map<Long,JSONArray> points=new TreeMap<>();
        JSONArray remote=out.optJSONArray("points");
        if(remote!=null)for(int i=0;i<remote.length();i++){
            JSONArray p=remote.optJSONArray(i);
            if(p!=null&&p.length()>=3&&p.optLong(0)>=from&&p.optLong(0)<to)points.put(p.optLong(0),p);
        }
        int known=Math.max(0,out.optInt("loc_points")-points.size());
        if(loc.isFile())try(BufferedReader in=new BufferedReader(new InputStreamReader(new FileInputStream(loc),StandardCharsets.UTF_8))){
            String line;
            while((line=in.readLine())!=null){
                try{
                    JSONObject o=new JSONObject(line);
                    String source=o.optString("src");
                    long t=o.optLong("t",0);
                    double lat=o.optDouble("lat"),lon=o.optDouble("lon");
                    if(t<from||t>=to||"ev".equals(source)||"hb".equals(source)||!Double.isFinite(lat)
                            ||!Double.isFinite(lon)||Math.abs(lat)>90||Math.abs(lon)>180)continue;
                    if(known>0&&!points.isEmpty()&&t<points.keySet().iterator().next())continue;
                    points.put(t,new JSONArray().put(t).put(lat).put(lon).put(o.optDouble("acc",0)).put("phone".equals(source)?1:0));
                }catch(Exception ignored){}
            }
        }catch(java.io.IOException ignored){}
        JSONArray locations=new JSONArray();int skip=points.size()-3000;
        JSONArray last=null;
        for(JSONArray p:points.values()){if(skip-->0)continue;locations.put(p);last=p;}
        out.put("ok",true).put("date",date).put("today",iso.format(new Date()).equals(date))
                .put("from",from).put("to",to).put("phoneOffline",!online)
                .put("segs",new JSONArray(clips.values())).put("points",locations).put("loc_points",points.size()+known);
        if(last!=null)out.put("last_loc",new JSONObject().put("t",last.optLong(0)).put("lat",last.optDouble(1))
                .put("lon",last.optDouble(2)).put("acc",last.optDouble(3,0)).put("src",last.optInt(4)==1?"phone":"watch"));
        return out;
    }
}
