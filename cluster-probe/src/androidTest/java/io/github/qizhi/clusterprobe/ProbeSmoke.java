package io.github.qizhi.clusterprobe;
import android.app.*;
import android.content.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

public class ProbeSmoke extends Instrumentation {
    @Override public void onCreate(Bundle args){super.onCreate(args);start();}
    interface Check{boolean ok()throws Exception;}
    static void require(boolean b,String message)throws Exception{if(!b)throw new Exception(message);}
    static void await(Check c,long ms,String description)throws Exception{
        long deadline=SystemClock.elapsedRealtime()+ms;
        do{if(c.ok())return;SystemClock.sleep(200);}while(SystemClock.elapsedRealtime()<deadline);
        throw new Exception("timeout: "+description);
    }
    static byte[] bytes(ZipFile z,String name)throws Exception{
        ZipEntry entry=z.getEntry(name);require(entry!=null,"missing "+name);try(InputStream in=z.getInputStream(entry);ByteArrayOutputStream out=new ByteArrayOutputStream()){MainActivity.copy(in,out,Long.MAX_VALUE);return out.toByteArray();}
    }
    static String text(ZipFile z,String name)throws Exception{return new String(bytes(z,name),MainActivity.UTF8);}
    static void verify(File f,boolean complete)throws Exception{
        require(f.isFile()&&f.length()>0,"missing ZIP");
        try(ZipFile z=new ZipFile(f)){
            String manifest=text(z,"SHA256-MANIFEST.txt");
            int count=0;
            for(String line:manifest.split("\n")){
                if(line.startsWith("SHA256")||line.isEmpty())continue;
                String[] p=line.split("  ",3);require(p.length==3,"manifest format");
                byte[] data=bytes(z,p[2]);require(data.length==Long.parseLong(p[1]),"size "+p[2]);
                require(MainActivity.hex(MessageDigest.getInstance("SHA-256").digest(data)).equals(p[0]),"digest "+p[2]);count++;
            }
            require(count==z.size()-1,"manifest coverage mismatch");
            if(complete){
                require(text(z,"hardware.txt").contains("SDK="+Build.VERSION.SDK_INT),"wrong SDK");
                require(text(z,"coverage.txt").contains("static-success=true"),"static scan failed");
                require(z.getEntry("packages_inventory.txt")!=null,"missing inventory");
                String timeline=text(z,"timeline.txt");for(int n=0;n<4;n++)require(timeline.contains("marker "+MainActivity.STAGES[n]),"missing captured stage "+n);
                require(text(z,"root-status.txt").contains("not requested"),"unexpected root");
                require(z.getEntry("capture-complete.txt")!=null,"missing completed marker");
            }else require(z.getEntry("RECOVERED_PARTIAL.txt")!=null,"partial report mislabeled");
        }
    }
    static Button button(View v,String label){
        if(v instanceof Button&&label.contentEquals(((Button)v).getText()))return (Button)v;
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int n=0;n<g.getChildCount();n++){Button b=button(g.getChildAt(n),label);if(b!=null)return b;}}
        return null;
    }
    static void requireClick(Button b){if(!b.performClick())throw new IllegalStateException("export button click failed");}
    @Override public void onStart(){
        Bundle out=new Bundle();
        try{
            Context c=getTargetContext();
            Intent launch=new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            MainActivity a=(MainActivity)startActivitySync(launch);waitForIdleSync();
            runOnMainSync(()->a.startProbe(false,false));
            await(()->MainActivity.Probe.running,15000,"service launch");
            await(()->MainActivity.Probe.staticDone,180000,"static pass");
            // Activity leaves foreground, but service continues and markers still arrive.
            runOnMainSync(()->a.moveTaskToBack(true));
            for(int n=0;n<4;n++){
                c.startService(new Intent(c,MainActivity.Probe.class).setAction("mark").putExtra("marker",MainActivity.STAGES[n]));
                SystemClock.sleep(2000);
            }
            c.startService(new Intent(c,MainActivity.Probe.class).setAction("stop"));
            await(()->!MainActivity.Probe.running&&!MainActivity.Probe.quiescing,180000,"normal finalization");
            File dir=MainActivity.latestSession(c.getFilesDir());require(dir!=null,"missing session");
            File report=MainActivity.report(dir);verify(report,true);
            MainActivity b=(MainActivity)startActivitySync(new Intent(c,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));waitForIdleSync();
            final Button export=button(b.getWindow().getDecorView(),"保存到 Download 文件夹");require(export!=null,"missing export UI");
            runOnMainSync(()->{requireClick(export);});
            try{await(()->!MainActivity.exportedPath.isEmpty()||MainActivity.exportStatus.startsWith("导出失败"),60000,"legacy external export");}
            catch(Exception e){throw new Exception(e+"; status="+MainActivity.exportStatus+"; storage="+Environment.getExternalStorageState()+"; download="+Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));}
            require(!MainActivity.exportedPath.isEmpty(),"export failed: "+MainActivity.exportStatus);
            File downloads=new File(MainActivity.exportedPath);
            require(downloads.getName().equals(report.getName()),"wrong output filename");
            require(MainActivity.digest(downloads).equals(MainActivity.digest(report)),"external copy digest");
            verify(downloads,true);
            out.putString("exportPath",downloads.getAbsolutePath());
            runOnMainSync(()->b.startProbe(false,false));
            await(()->MainActivity.Probe.running&&MainActivity.Probe.staticDone,180000,"second capture static pass");
            File partial=MainActivity.latestSession(c.getFilesDir());require(partial!=null&&!partial.equals(dir),"new session pointer");
            c.stopService(new Intent(c,MainActivity.Probe.class));
            await(()->!MainActivity.Probe.running&&!MainActivity.Probe.quiescing,30000,"interrupted service quiescence");
            require(!MainActivity.report(partial).exists(),"interruption should not create normal report");
            verify(MainActivity.pack(partial,true),false);
            out.putString("stream","\nSMOKE_PASS API="+Build.VERSION.SDK_INT+" install/start/background/markers/zip/digests/export/recovery path="+out.getString("exportPath")+"\n");
            finish(Activity.RESULT_OK,out);
        }catch(Throwable e){out.putString("stream","\nSMOKE_FAIL "+android.util.Log.getStackTraceString(e)+"\n");finish(Activity.RESULT_CANCELED,out);}
    }
}
