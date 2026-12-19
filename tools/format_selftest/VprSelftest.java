import com.dsh.v4tune.audio.Demo;
import com.dsh.v4tune.format.VprIO;
import com.dsh.v4tune.model.*;
import java.io.*;
import java.util.*;
import java.util.zip.*;
public class VprSelftest {
 static int pass=0,fail=0;
 static void ok(boolean c,String name){System.out.println((c?"PASS ":"FAIL ")+name);if(c)pass++;else fail++;}
 static byte[] write(Song s,boolean v7)throws Exception{ByteArrayOutputStream b=new ByteArrayOutputStream();VprIO.write(s,b,v7);return b.toByteArray();}
 static String entry(byte[] d)throws Exception{ZipInputStream z=new ZipInputStream(new ByteArrayInputStream(d));ZipEntry e;while((e=z.getNextEntry())!=null){if(e.getName().equals("Project/sequence.json")){ByteArrayOutputStream b=new ByteArrayOutputStream();byte[] q=new byte[4096];int n;while((n=z.read(q))>0)b.write(q,0,n);z.close();return new String(b.toByteArray(),"UTF-8");}}z.close();return null;}
 public static void main(String[] a)throws Exception{
  Song s=Demo.twinkle();
  s.masterName="格式测试";
  s.tempos.add(new long[]{2880,15000});
  s.timeSigs.add(new int[]{3840,3,4});
  Part p=s.tracks.get(0).parts.get(0);
  ControlCurve dyn=p.ctrl("DYN");dyn.putRaw(480,70);dyn.putRaw(1440,96);dyn.putRaw(2880,52);
  p.ctrl("BRE").putRaw(480,60);p.ctrl("GEN").putRaw(480,40);p.ctrl("BRI").putRaw(480,80);
  Track t2=new Track();t2.name="和声";t2.mute=true;Part q=new Part();q.name="下声部";q.pos=1920;q.dur=1920;Note n2=new Note();n2.pos=1920;n2.dur=720;n2.key=55;n2.vel=80;n2.lyric="luo";q.notes.add(n2);t2.parts.add(q);s.tracks.add(t2);
  for(boolean v7:new boolean[]{false,true}){
   String tag=v7?"vprx":"vpr";byte[] d=write(s,v7);String json=entry(d);
   ok(json!=null&&json.contains("\"masterTrack\"")&&json.contains("\"tracks\""),tag+" ZIP contains Project/sequence.json with root");
   ok(json.contains(v7?"\"major\":7":"\"major\":5"),tag+" version major");
   ok(json.contains("\"name\":\"dynamics\"")&&json.contains("\"name\":\"breathiness\""),tag+" controllers dynamics/breathiness present");
   Song r=VprIO.read(d);
   ok("格式测试".equals(r.masterName),tag+" title roundtrip");
   ok(r.tracks.size()==2,tag+" track count");
   ok(r.tracks.get(0).parts.get(0).notes.size()==14,tag+" note count");
   Note x=r.tracks.get(0).parts.get(0).notes.get(0);Note y=p.notes.get(0);
   ok(x.pos==y.pos&&x.dur==y.dur&&x.key==y.key&&x.vel==y.vel&&x.lyric.equals(y.lyric),tag+" first note pos/dur/key/vel/lyric");
   Note xl=r.tracks.get(0).parts.get(0).notes.get(13);Note yl=p.notes.get(13);
   ok(xl.pos==yl.pos&&xl.key==yl.key&&xl.lyric.equals(yl.lyric),tag+" last note");
   ok(r.tempos.size()==2&&r.tempos.get(1)[0]==2880&&r.tempos.get(1)[1]==15000,tag+" tempos");
   ok(r.timeSigs.size()==2&&r.timeSigs.get(1)[0]==3840&&r.timeSigs.get(1)[1]==3&&r.timeSigs.get(1)[2]==4,tag+" time signatures");
   ControlCurve rc=r.tracks.get(0).parts.get(0).ctrl("DYN");
   ok(rc!=null&&rc.pts.size()==3&&rc.pts.get(1).t==1440&&Math.abs(rc.pts.get(1).v-96)<.01,tag+" DYN curve");
   ok(r.tracks.get(1).mute&&r.tracks.get(1).name.equals("和声")&&r.tracks.get(1).parts.get(0).notes.get(0).key==55,tag+" second track mute/name/note");
   File f=new File("build/vpr_selftest_"+tag+"."+tag);FileOutputStream fo=new FileOutputStream(f);fo.write(d);fo.close();System.out.println("WROTE "+f+" "+d.length+" bytes");
  }
  try{VprIO.read("not a zip".getBytes("UTF-8"));ok(false,"non-ZIP rejected");}catch(Exception e){ok(true,"non-ZIP rejected");}
  System.out.println("VPR_SELFTEST PASS="+pass+" FAIL="+fail);if(fail>0)System.exit(1);
 }
}
