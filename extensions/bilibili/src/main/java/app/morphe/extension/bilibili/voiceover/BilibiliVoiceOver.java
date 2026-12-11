package app.morphe.extension.bilibili.voiceover;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.morphe.extension.shared.translation.TextTranslator;

/** Bilibili-specific subtitle integration; all host objects are handled reflectively. */
public final class BilibiliVoiceOver {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final int BUTTON_ID = 0x6d6f7270;
    private static final Object LOCK = new Object();
    private static volatile WeakReference<Activity> activity = new WeakReference<>(null);
    private static volatile List<Track> tracks = Collections.emptyList();
    private static volatile List<Cue> cues = Collections.emptyList();
    private static volatile boolean enabled;
    private static volatile long startRealtime;
    private static volatile long positionHint = -1;
    private static volatile long positionHintRealtime;
    private static volatile int lastCue = -1;
    private static volatile MediaPlayer player;
    private static volatile boolean lifecycleRegistered;

    private BilibiliVoiceOver() {}

    public static synchronized void onApplicationCreate(Application application) {
        if (lifecycleRegistered) return;
        lifecycleRegistered = true;
        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity host, Bundle state) {
                if ("tv.danmaku.bili.MainActivityV2".equals(host.getClass().getName())) {
                    onActivityCreate(host);
                }
            }
            @Override public void onActivityStarted(Activity activity) {}
            @Override public void onActivityResumed(Activity activity) {}
            @Override public void onActivityPaused(Activity activity) {}
            @Override public void onActivityStopped(Activity activity) {}
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
            @Override public void onActivityDestroyed(Activity activity) {}
        });
    }

    public static void onActivityCreate(Activity host) {
        activity = new WeakReference<>(host);
        MAIN.post(() -> installButton(host));
    }

    /** Called from both subtitle protobuf variants in 9.23.0. */
    public static void onSubtitleTracks(List<?> source) {
        if (source == null || source.isEmpty()) return;
        ArrayList<Track> found = new ArrayList<>();
        for (Object item : source) {
            try {
                String url = value(item, "getSubtitleUrl");
                if (url.startsWith("//")) url = "https:" + url;
                if (!url.startsWith("https://")) continue;
                String language = value(item, "getLan");
                String label = value(item, "getLanDoc");
                if (label.isEmpty()) label = language.isEmpty() ? "Subtitle" : language;
                found.add(new Track(label, language, url));
            } catch (Throwable ignored) { }
        }
        if (!found.isEmpty()) {
            tracks = Collections.unmodifiableList(found);
            Activity host = activity.get();
            if (host != null) MAIN.post(() -> installButton(host));
        }
    }

    /** Exact player-position hooks may update this without coupling the extension to host classes. */
    public static long onPlaybackPosition(long milliseconds) {
        if (milliseconds >= 0) {
            positionHint = milliseconds;
            positionHintRealtime = SystemClock.elapsedRealtime();
        }
        return milliseconds;
    }

    private static String value(Object object, String methodName) throws Exception {
        Method method = object.getClass().getMethod(methodName);
        Object value = method.invoke(object);
        return value == null ? "" : String.valueOf(value);
    }

    private static void installButton(Activity host) {
        if (host.isFinishing()) return;
        ViewGroup decor = host.getWindow().getDecorView() instanceof ViewGroup ?
                (ViewGroup) host.getWindow().getDecorView() : null;
        if (decor == null || decor.findViewById(BUTTON_ID) != null) return;
        Button button = new Button(host);
        button.setId(BUTTON_ID);
        button.setText("ខ្មែរ");
        button.setTextColor(Color.WHITE);
        button.setTextSize(12);
        button.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xcc1689d8); bg.setCornerRadius(dp(host, 24));
        button.setBackground(bg);
        button.setContentDescription("Khmer subtitle voice over");
        button.setOnClickListener(v -> showSheet(host));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(host, 78), dp(host, 46), Gravity.END | Gravity.BOTTOM);
        lp.setMargins(dp(host, 12), dp(host, 12), dp(host, 16), dp(host, 84));
        decor.addView(button, lp);
    }

    private static void showSheet(Activity host) {
        Dialog dialog = new Dialog(host);
        LinearLayout panel = new LinearLayout(host); panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(host, 22), dp(host, 18), dp(host, 22), dp(host, 24));
        GradientDrawable bg = new GradientDrawable(); bg.setColor(0xff202124); bg.setCornerRadii(new float[]{28,28,28,28,0,0,0,0}); panel.setBackground(bg);
        TextView title = text(host, "បកប្រែសំឡេងជាភាសាខ្មែរ", 20, Color.WHITE); panel.addView(title);
        TextView detail = text(host, "Subtitle/CC → Google Translate → Khmer TTS", 13, 0xffc9cdd2); panel.addView(detail);
        List<Track> snapshot = tracks;
        if (snapshot.isEmpty()) {
            panel.addView(text(host, "វីដេអូនេះមិនទាន់មាន subtitle/CC ដែលអាចប្រើបានទេ។", 15, 0xffffb4ab));
        } else {
            for (Track track : snapshot) {
                Button choose = new Button(host);
                choose.setAllCaps(false); choose.setText((enabled ? "បញ្ឈប់" : "ចាប់ផ្ដើម") + " — " + track.label);
                choose.setOnClickListener(v -> { if (enabled) stop(host, "បានបញ្ឈប់"); else start(host, track); dialog.dismiss(); });
                panel.addView(choose, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        }
        dialog.setContentView(panel);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent); window.setGravity(Gravity.BOTTOM);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        dialog.setOnShowListener(x -> { Window w=dialog.getWindow(); if(w!=null) w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); });
        dialog.show();
    }

    private static TextView text(Activity host, String value, int size, int color) {
        TextView view = new TextView(host); view.setText(value); view.setTextSize(size); view.setTextColor(color);
        view.setPadding(0, dp(host, 5), 0, dp(host, 8)); return view;
    }

    private static void start(Activity host, Track track) {
        enabled = false; cues = Collections.emptyList(); lastCue = -1;
        Toast.makeText(host, "កំពុងទាញយក និងបកប្រែ subtitle…", Toast.LENGTH_LONG).show();
        WORKER.execute(() -> {
            try {
                List<Cue> parsed = fetch(track.url);
                if (parsed.isEmpty()) throw new IllegalStateException("Subtitle track is empty");
                translate(parsed);
                cues = Collections.unmodifiableList(parsed); enabled = true;
                startRealtime = SystemClock.elapsedRealtime(); positionHint = -1; lastCue = -1;
                MAIN.post(() -> { Toast.makeText(host, "Khmer voice-over បានចាប់ផ្ដើម", Toast.LENGTH_SHORT).show(); tick(); });
            } catch (Throwable error) {
                stop(host, "មិនអាចរៀបចំ subtitle/CC បានទេ: " + shortMessage(error));
            }
        });
    }

    private static List<Cue> fetch(String url) throws Exception {
        HttpURLConnection connection=(HttpURLConnection)new URL(url).openConnection();
        connection.setConnectTimeout(12000); connection.setReadTimeout(20000); connection.setRequestProperty("Accept","application/json,text/plain");
        try {
            if (connection.getResponseCode()!=200) throw new IllegalStateException("Subtitle HTTP " + connection.getResponseCode());
            byte[] bytes=read(connection.getInputStream(),4*1024*1024); JSONObject root=new JSONObject(new String(bytes,"UTF-8"));
            JSONArray body=root.optJSONArray("body"); if(body==null) body=root.optJSONArray("events");
            ArrayList<Cue> result=new ArrayList<>();
            if(body!=null) for(int i=0;i<body.length();i++) { JSONObject row=body.optJSONObject(i); if(row==null) continue;
                double from=row.optDouble("from",row.optDouble("start",-1)); double to=row.optDouble("to",row.optDouble("end",-1));
                String content=row.optString("content",row.optString("text","")).trim();
                if(from>=0 && to>from && !content.isEmpty()) result.add(new Cue((long)(from*1000),(long)(to*1000),content)); }
            return result;
        } finally { connection.disconnect(); }
    }

    private static void translate(List<Cue> source) throws Exception {
        for (int offset=0; offset<source.size();) {
            ArrayList<String> lines=new ArrayList<>(); int chars=0; int end=offset;
            while(end<source.size() && chars+source.get(end).text.length()+1<=TextTranslator.MAXIMUM_BATCH_CHARACTERS) { lines.add(source.get(end).text); chars+=source.get(end).text.length()+1; end++; }
            if(lines.isEmpty()) { lines.add(source.get(end).text); end++; }
            List<String> translated=TextTranslator.translate(lines,"km");
            if(translated.size()!=lines.size()) throw new IllegalStateException("Translation line count mismatch");
            for(int i=0;i<translated.size();i++) source.get(offset+i).text=translated.get(i);
            offset=end;
        }
    }

    private static void tick() {
        if (!enabled) return;
        long now=positionHint>=0 && SystemClock.elapsedRealtime()-positionHintRealtime<1500 ? positionHint : SystemClock.elapsedRealtime()-startRealtime;
        List<Cue> current=cues;
        for(int i=Math.max(0,lastCue+1);i<current.size();i++) {
            Cue cue=current.get(i); if(cue.start>now+150) break;
            if(now>=cue.start-150 && now<cue.end && i!=lastCue) { lastCue=i; speak(cue); break; }
        }
        MAIN.postDelayed(BilibiliVoiceOver::tick,120);
    }

    private static void speak(Cue cue) {
        WORKER.execute(() -> { try {
            byte[] audio=KhmerTtsClient.synthesize(cue.text); if(!enabled || audio.length==0) return;
            Activity host=activity.get(); if(host==null) return; File file=File.createTempFile("morphe-km-",".audio",host.getCacheDir());
            try(FileOutputStream out=new FileOutputStream(file)){out.write(audio);} MAIN.post(() -> play(file));
        } catch(Throwable error) { Activity host=activity.get(); if(host!=null) MAIN.post(() -> Toast.makeText(host,"Khmer TTS: "+shortMessage(error),Toast.LENGTH_SHORT).show()); }});
    }

    private static void play(File file) {
        if(!enabled){file.delete();return;} synchronized(LOCK){ try { if(player!=null){player.release();player=null;} MediaPlayer next=new MediaPlayer();
            next.setDataSource(file.getAbsolutePath()); next.setOnCompletionListener(p->{p.release();file.delete(); synchronized(LOCK){if(player==p)player=null;}});
            next.setOnErrorListener((p,w,e)->{p.release();file.delete();synchronized(LOCK){if(player==p)player=null;}return true;}); next.prepare(); player=next; next.start();
        } catch(Throwable ignored){file.delete();} }
    }

    private static void stop(Activity host,String message) { enabled=false; cues=Collections.emptyList(); synchronized(LOCK){if(player!=null){player.release();player=null;}} MAIN.post(() -> Toast.makeText(host,message,Toast.LENGTH_LONG).show()); }
    private static byte[] read(InputStream in,int max) throws Exception { try(InputStream input=in;ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[8192];int n;while((n=input.read(b))!=-1){if(out.size()+n>max)throw new IllegalStateException("Response too large");out.write(b,0,n);}return out.toByteArray();} }
    private static String shortMessage(Throwable e){String m=e.getMessage();if(m==null||m.isEmpty())m=e.getClass().getSimpleName();return m.length()>180?m.substring(0,180):m;}
    private static int dp(Activity host,int value){return (int)(value*host.getResources().getDisplayMetrics().density+0.5f);}
    private static final class Track { final String label,language,url; Track(String l,String g,String u){label=l;language=g;url=u;} }
    private static final class Cue { final long start,end; volatile String text; Cue(long s,long e,String t){start=s;end=e;text=t;} }
}
