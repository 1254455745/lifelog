package com.zhenan.lifelogphone;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 仅在用户点开手机本地录音而 Mac 没有波形时使用。边解码边统计，不把整段 PCM
 * 读到 WebView，不写文件。这里不进行人声判断，避免把噪声标成语音。
 */
final class LocalWave {
    private final Map<String,JSONObject> recent = new LinkedHashMap<String,JSONObject>(32,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,JSONObject> e){return size()>24;}
    };
    private volatile int latest;
    private synchronized int request(){return ++latest;}
    private final Object decoderLock=new Object();

    JSONObject get(File f) throws Exception {
        String key=f.getName()+"_"+f.lastModified()+"_"+f.length();
        synchronized(recent){if(recent.containsKey(key))return recent.get(key);}
        int id=request();
        synchronized(decoderLock){
            if(id!=latest||Thread.currentThread().isInterrupted())return null;
            synchronized(recent){if(recent.containsKey(key))return recent.get(key);}
            JSONObject result=decode(f,id);
            if(result!=null)synchronized(recent){recent.put(key,result);}
            return result;
        }
    }
    private JSONObject decode(File file,int id) throws Exception {
        MediaExtractor input=new MediaExtractor();
        MediaCodec codec=null;
        try {
            input.setDataSource(file.getAbsolutePath());
            int track=0;
            while(track<input.getTrackCount()&&!input.getTrackFormat(track).getString(MediaFormat.KEY_MIME,"").startsWith("audio/"))track++;
            if(track>=input.getTrackCount())return null;
            MediaFormat source=input.getTrackFormat(track);
            long us=source.getLong(MediaFormat.KEY_DURATION,0);
            if(us<=0||us>3600_000_000L)return null;
            int bins=(int)Math.max(128,Math.min(720,us/150_000L));
            double[] energy=new double[bins];
            int[] samples=new int[bins];
            input.selectTrack(track);
            codec=MediaCodec.createDecoderByType(source.getString(MediaFormat.KEY_MIME));
            codec.configure(source,null,null,0);
            codec.start();
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            boolean sent=false,finished=false;
            int sampleRate=source.getInteger(MediaFormat.KEY_SAMPLE_RATE,16000);
            int channels=source.getInteger(MediaFormat.KEY_CHANNEL_COUNT,1);
            int encoding=AudioFormat.ENCODING_PCM_16BIT;
            long deadline=SystemClock.elapsedRealtime()+18000L;
            while(!finished){
                if(id!=latest||Thread.currentThread().isInterrupted()||SystemClock.elapsedRealtime()>=deadline)return null;
                if(!sent){
                    int i=codec.dequeueInputBuffer(1000);
                    if(i>=0){
                        ByteBuffer buf=codec.getInputBuffer(i);
                        if(buf==null)return null;
                        buf.clear();
                        int size=input.readSampleData(buf,0);
                        if(size<0){
                            sent=true;
                            codec.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        }else{
                            codec.queueInputBuffer(i,0,size,input.getSampleTime(),0);
                            input.advance();
                        }
                    }
                }
                int output=codec.dequeueOutputBuffer(info,sent?8000:1000);
                if(output==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                    MediaFormat format=codec.getOutputFormat();
                    sampleRate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE,sampleRate);
                    channels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT,channels);
                    encoding=format.getInteger(MediaFormat.KEY_PCM_ENCODING,encoding);
                    if(sampleRate<=0||channels<1||channels>8||
                            (encoding!=AudioFormat.ENCODING_PCM_16BIT&&encoding!=AudioFormat.ENCODING_PCM_FLOAT))return null;
                } else if(output>=0){
                    try{
                        ByteBuffer pcm=codec.getOutputBuffer(output);
                        if(pcm!=null&&info.size>0&&(info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0){
                            pcm.order(ByteOrder.nativeOrder());
                            int step=(encoding==AudioFormat.ENCODING_PCM_FLOAT?4:2)*channels;
                            int frames=info.size/step;
                            for(int n=0;n<frames;n+=4){
                                int offset=info.offset+n*step;
                                double x=encoding==AudioFormat.ENCODING_PCM_FLOAT?pcm.getFloat(offset):pcm.getShort(offset)/32768.0;
                                long t=info.presentationTimeUs+n*1_000_000L/sampleRate;
                                if(t<0||t>=us)continue;
                                int slot=(int)(t*bins/us);
                                energy[slot]+=x*x;samples[slot]++;
                            }
                        }
                        finished=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
                    }finally{codec.releaseOutputBuffer(output,false);}
                }
            }
            double[] db=new double[bins];
            for(int i=0;i<bins;i++)db[i]=10*Math.log10(Math.max(1e-10,energy[i]/Math.max(1,samples[i])));
            double[] sorted=db.clone();Arrays.sort(sorted);
            double top=sorted[(int)(bins*.985)];
            double floor=Math.max(-94,Math.min(top-24,sorted[bins/10]));
            JSONArray peaks=new JSONArray();
            for(double level:db)peaks.put(Math.round(1000*Math.min(1,Math.max(0,(level-floor)/Math.max(24,top-floor))))/1000.0);
            return new JSONObject().put("ok",true).put("dur",us/1e6).put("peaks",peaks).put("local",true);
        } finally {
            if(codec!=null)try{codec.release();}catch(RuntimeException ignored){}
            input.release();
        }
    }
}
