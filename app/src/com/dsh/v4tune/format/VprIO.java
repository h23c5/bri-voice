package com.dsh.v4tune.format;

import com.dsh.v4tune.ai.Json;
import com.dsh.v4tune.model.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/** VOCALOID 5/6 .vpr and VOCALOID 7 .vprx: ZIP containing Project/sequence.json. Pure Java. */
public final class VprIO {
    private VprIO() { }
    private static final int MAX_JSON = 64 * 1024 * 1024;
    private static final String ENTRY = "Project/sequence.json";
    private static final String[] V4_IDS = {"DYN","BRE","GEN","BRI","OPE"};
    private static final String[] VPR_IDS = {"dynamics","breathiness","gender","brightness","opening"};

    public static boolean isVprZip(byte[] d) { return d != null && d.length >= 4 && d[0]=='P' && d[1]=='K' && d[2]==3 && d[3]==4; }

    public static Song read(byte[] data) throws Exception {
        String json = null;
        ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(data));
        try {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (!ENTRY.equals(e.getName().replace('\\', '/'))) continue;
                ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[8192]; int n;
                while ((n = zin.read(buf)) > 0) { if (b.size() + n > MAX_JSON) throw new Exception("VPR 工程过大"); b.write(buf,0,n); }
                json = new String(b.toByteArray(), StandardCharsets.UTF_8); break;
            }
        } finally { try { zin.close(); } catch (Throwable ignored) { } }
        if (json == null) throw new Exception("不是 VPR/VPRX：ZIP 内缺少 " + ENTRY);
        Object rootObj = Json.parse(json); Map<String,Object> root = Json.asMap(rootObj);
        if (root == null) throw new Exception("VPR 根节点不是 JSON 对象");
        Map<String,Object> master = obj(root.get("masterTrack"));
        if (master == null) throw new Exception("VPR 缺少 masterTrack");
        Map<String,Object> ver = obj(root.get("version"));
        int major = (int) num(ver, "major", 5);
        if (major < 5 || major > 7) throw new Exception("不支持的 VPR 版本: " + major);
        Song song = Song.empty();
        song.voices.clear(); song.tracks.clear(); song.tempos.clear(); song.timeSigs.clear();
        song.version = major + ".0.0.0"; song.vendor = str(root, "vender", "Yamaha Corporation");
        song.masterName = str(root, "title", "Untitled");
        List<Object> vv = Json.asList(root.get("voices"));
        if (vv != null) for (Object o : vv) { Map<String,Object> m = obj(o); if (m == null) continue; Voice v = new Voice(); v.bs=0; v.pc=0; v.compID=str(m,"compID",""); v.name=str(m,"name","Singer"); v.lang=2; song.voices.add(v); }
        if (song.voices.isEmpty()) { Voice v = Song.empty().voices.get(0); song.voices.add(v); }
        // tempo: VPR stores BPM * 100
        List<Object> te = events(master, "tempo");
        if (te != null) for (Object o : te) { Map<String,Object> m = obj(o); if (m == null) continue; double v = num(m,"value",12000); if (v <= 0) continue; song.tempos.add(new long[]{Math.max(0,lng(m,"pos",0)), Math.round(v)}); }
        if (song.tempos.isEmpty()) song.tempos.add(new long[]{0,12000});
        // time signature bar index -> absolute tick with 480 PPQ
        List<Object> si = events(master, "timeSig");
        if (si != null) { int prevBar=0, prevNu=4, prevDe=4; long tick=0; boolean first=true; for (Object o : si) { Map<String,Object> m = obj(o); if (m == null) continue; int bar=(int)lng(m,"bar",0), nu=(int)num(m,"numer",4), de=(int)num(m,"denom",4); if (nu<=0) nu=4; if (de<=0) de=4; if (first) { tick = Math.round(bar * 480.0 * 4 * prevNu / prevDe); first=false; } else { tick += Math.round((bar-prevBar) * 480.0 * 4 * prevNu / prevDe); } song.timeSigs.add(new int[]{(int)Math.max(0,tick),nu,de}); prevBar=bar; prevNu=nu; prevDe=de; } }
        if (song.timeSigs.isEmpty()) song.timeSigs.add(new int[]{0,4,4});
        List<Object> trs = Json.asList(root.get("tracks"));
        if (trs == null) throw new Exception("VPR 缺少 tracks");
        int ti=0;
        for (Object to : trs) { Map<String,Object> tm = obj(to); if (tm == null) continue; int type=(int)num(tm,"type",0); if (type==1) continue; Track tr=new Track(); tr.no=ti++; tr.name=str(tm,"name","Track"); tr.mute=bool(tm,"isMuted",false); tr.solo=bool(tm,"isSoloMode",false)||num(tm,"soloState",0)>0; tr.audio=false;
            Map<String,Object> tv = obj(tm.get("voice")); String trVoice = tv==null?"":str(tv,"compID","");
            List<Object> parts = Json.asList(tm.get("parts")); if (parts == null) continue;
            for (Object po : parts) { Map<String,Object> pm=obj(po); if (pm==null) continue; Part p=new Part(); p.pos=Math.max(0,lng(pm,"pos",0)); p.name=str(pm,"name","Part"); p.dur=Math.max(0,lng(pm,"duration",0)); p.comment="";
                Map<String,Object> pv=obj(pm.get("voice")); String comp=pv!=null?str(pv,"compID",""):trVoice; int lang=4; if (pv!=null && pv.get("langID") instanceof Number) lang=((Number)pv.get("langID")).intValue(); else if (tv!=null && tv.get("langID") instanceof Number) lang=((Number)tv.get("langID")).intValue(); int vi=0; for (int k=0;k<song.voices.size();k++) if (song.voices.get(k).compID.equals(comp)) { vi=k; break; } p.bs=vi; p.pc=0; Voice vvx=song.voices.get(vi); if (comp.length()>0 && vvx.compID.length()==0) vvx.compID=comp; vvx.lang = lang==4?2:(lang==1?1:(lang==0?0:2));
                List<Object> notes=Json.asList(pm.get("notes")); long maxEnd=0;
                if (notes!=null) for (Object no:notes) { Map<String,Object> nm=obj(no); if (nm==null) continue; Note nt=new Note(); nt.pos=p.pos+Math.max(0,lng(nm,"pos",0)); nt.dur=Math.max(1,lng(nm,"duration",1)); nt.key=(int)Math.max(0,Math.min(127,num(nm,"number",60))); nt.vel=(int)Math.max(0,Math.min(127,num(nm,"velocity",64))); nt.lyric=str(nm,"lyric","a"); nt.phoneme=""; nt.lockPhoneme=false; p.notes.add(nt); maxEnd=Math.max(maxEnd,nt.end()); }
                if (maxEnd>0) p.dur=Math.max(p.dur, maxEnd-p.pos);
                List<Object> cts=Json.asList(pm.get("controllers"));
                if (cts!=null) for (Object co:cts) { Map<String,Object> cm=obj(co); if (cm==null) continue; String cn=str(cm,"name",""); int ci=-1; for (int k=0;k<VPR_IDS.length;k++) if (VPR_IDS[k].equals(cn)||V4_IDS[k].equals(cn)) { ci=k; break; } if (ci<0) continue; ControlCurve c=p.ctrl(V4_IDS[ci]); List<Object> evs=Json.asList(cm.get("events")); if (evs==null) continue; for (Object eo:evs) { Map<String,Object> em=obj(eo); if (em==null) continue; Object val=em.get("value"); if (!(val instanceof Number)) continue; c.putRaw(p.pos+lng(em,"pos",0),((Number)val).doubleValue()); } }
                tr.parts.add(p);
            }
            song.tracks.add(tr);
        }
        if (song.tracks.isEmpty()) { Track tr=new Track(); tr.name="Track1"; song.tracks.add(tr); }
        for (Track t:song.tracks) for (Part p:t.parts) p.sortNotes();
        return song;
    }

    public static void write(Song song, OutputStream out, boolean vprx) throws Exception {
        int len=Math.max(1,song.voices.size()); Voice first=song.voices.isEmpty()?Song.empty().voices.get(0):song.voices.get(0);
        if (first.compID==null||first.compID.length()==0) first.compID="BL8CEAM5N4XN3LFK";
        if (first.name==null||first.name.length()==0) first.name="Singer";
        long endTick=Math.max(1,song.maxTick());
        List<String> tempoEv=new ArrayList<>();
        if (song.tempos.isEmpty()) tempoEv.add(point(0,12000)); else for (long[] t:song.tempos) { tempoEv.add(point(t[0],t[1])); endTick=Math.max(endTick,t[0]); }
        List<String> sigEv=new ArrayList<>(); int prevBar=0, pn=4, pd=4; long ptick=0; boolean sf=true;
        for (int[] s:song.timeSigs) { int nu=s.length>1?s[1]:4, de=s.length>2?s[2]:4; if (nu<=0) nu=4; if (de<=0) de=4; long tick=Math.max(0,s[0]); int bar; if (sf) { bar=(int)Math.round(tick/(480.0*4*pn/pd)); sf=false; } else { bar=prevBar+(int)Math.round((tick-ptick)/(480.0*4*pn/pd)); } sigEv.add(Json.obj("bar",bar,"denom",de,"numer",nu)); prevBar=bar; pn=nu; pd=de; ptick=tick; }
        if (sigEv.isEmpty()) sigEv.add(Json.obj("bar",0,"denom",4,"numer",4));
        String tempo="{\"isFolded\":true,\"events\":"+arr(tempoEv)+",\"global\":{\"isEnabled\":true,\"value\":12000},\"height\":0}";
        String timeSig="{\"isFolded\":true,\"events\":"+arr(sigEv)+"}";
        String volume="{\"isFolded\":true,\"height\":0,\"events\":["+point(0,0)+"]}";
        StringBuilder ms=new StringBuilder("{");
        ms.append("\"loop\":{\"isEnabled\":true,\"begin\":0,\"end\":").append(endTick).append("},");
        if (vprx) ms.append("\"measureOffset\":0,");
        ms.append("\"samplingRate\":44100,\"tempo\":").append(tempo).append(",\"timeSig\":").append(timeSig).append(",\"volume\":").append(volume).append(",\"mainTuning\":440");
        if (vprx) ms.append(",\"isAllAudioEffectsBypassed\":false,\"audioEffects\":[]");
        ms.append("}");
        List<String> trackJs=new ArrayList<>(); int tno=0;
        for (Track t:song.tracks) { if (t.audio) continue; tno++; List<String> partJs=new ArrayList<>();
            for (Part p:t.parts) { List<Note> ns=new ArrayList<>(p.notes); Collections.sort(ns,new Comparator<Note>(){public int compare(Note a,Note b){int c=Long.compare(a.pos,b.pos);return c!=0?c:Integer.compare(a.key,b.key);}}); Voice v=song.voice(p.bs,p.pc); if (v==null||v.compID==null||v.compID.length()==0) v=first; int lang=langId(v.lang); long partEnd=Math.max(p.end(),1); List<String> njs=new ArrayList<>(); for (Note n:ns) { partEnd=Math.max(partEnd,n.end()); njs.add("{\"pos\":"+n.pos+",\"duration\":"+Math.max(1,n.dur)+",\"exp\":{\"opening\":127},\"langID\":"+lang+",\"lyric\":"+Json.quote(n.lyric==null?"a":n.lyric)+",\"number\":"+n.key+",\"velocity\":"+n.vel+",\"isProtected\":false}"); }
                List<String> ctr=new ArrayList<>(); for (int k=0;k<V4_IDS.length;k++) { ControlCurve c=p.ctrls.get(V4_IDS[k]); if (c==null||c.pts.isEmpty()) continue; List<String> ev=new ArrayList<>(); for (ControlCurve.P q:c.pts) ev.add(point(Math.max(0,q.t),Math.round(q.v))); ctr.add("{\"name\":\""+VPR_IDS[k]+"\",\"events\":"+arr(ev)+"}"); }
                StringBuilder ps=new StringBuilder("{"); ps.append("\"name\":").append(Json.quote(p.name==null?"":p.name)).append(",\"pos\":0,\"duration\":").append(partEnd).append(",\"audioEffects\":[],\"midiEffects\":[],\"notes\":").append(arr(njs)).append(",\"styleName\":\"No Effect\""); if (!vprx) ps.append(",\"voice\":{\"compID\":").append(Json.quote(v.compID)).append(",\"langID\":").append(lang).append("}"); if (!ctr.isEmpty()) ps.append(",\"controllers\":").append(arr(ctr)); ps.append("}"); partJs.add(ps.toString());
            }
            StringBuilder ts=new StringBuilder("{"); ts.append("\"busNo\":0,\"color\":0,\"height\":0,\"isMuted\":").append(t.mute).append(","); if (vprx) ts.append("\"soloState\":").append(t.solo?1:0).append(",\"isTrackOn\":true,\"takeNumber\":0,"); else ts.append("\"isSoloMode\":").append(t.solo).append(","); ts.append("\"name\":").append(Json.quote(t.name==null?"Track":t.name)).append(",\"panpot\":{\"isFolded\":true,\"height\":0,\"events\":[").append(point(0,0)).append("]},\"volume\":{\"isFolded\":true,\"height\":0,\"events\":[]},\"audioEffects\":[]"); if (vprx) { Voice v=song.voice(0,0); if (v==null||v.compID==null||v.compID.length()==0) v=first; ts.append(",\"voice\":{\"compID\":").append(Json.quote(v.compID)).append(",\"langID\":").append(langId(v.lang)).append("},\"midiEffects\":[]"); } ts.append(",\"type\":0,\"parts\":").append(arr(partJs)).append("}"); trackJs.add(ts.toString());
        }
        if (trackJs.isEmpty()) trackJs.add("{\"busNo\":0,\"color\":0,\"height\":0,\"isMuted\":false,"+(vprx?"\"soloState\":0,\"isTrackOn\":true,\"takeNumber\":0,":"\"isSoloMode\":false,")+"\"name\":\"Track1\",\"panpot\":{\"isFolded\":true,\"height\":0,\"events\":["+point(0,0)+"]},\"volume\":{\"isFolded\":true,\"height\":0,\"events\":[]},\"audioEffects\":[],\"type\":0,\"parts\":[]}");
        List<String> voiceJs=new ArrayList<>(); Set<String> seen=new HashSet<>(); for (Voice v:song.voices) { String id=v.compID==null?"":v.compID; if (id.length()==0||!seen.add(id)) continue; voiceJs.add(Json.obj("compID",id,"name",v.name==null?"Singer":v.name)); } if (voiceJs.isEmpty()) voiceJs.add(Json.obj("compID",first.compID,"name",first.name));
        StringBuilder js=new StringBuilder("{"); js.append("\"masterTrack\":").append(ms).append(",\"title\":").append(Json.quote(song.masterName==null?"":song.masterName)).append(",\"tracks\":").append(arr(trackJs)).append(",\"vender\":\"Yamaha Corporation\",\"version\":{\"major\":").append(vprx?7:5).append(",\"minor\":0,\"revision\":0},\"voices\":").append(arr(voiceJs)).append("}");
        ZipOutputStream z=new ZipOutputStream(out); ZipEntry e=new ZipEntry(ENTRY); e.setTime(1700000000000L); z.putNextEntry(e); z.write(js.toString().getBytes(StandardCharsets.UTF_8)); z.closeEntry(); z.finish();
    }

    private static int langId(int v4lang) { return v4lang==0?0:(v4lang==1?1:4); }
    private static String arr(List<String> xs) { StringBuilder b=new StringBuilder("["); for(int i=0;i<xs.size();i++){if(i>0)b.append(',');b.append(xs.get(i));} return b.append(']').toString(); }
    private static String point(long pos, Number value) { return Json.obj("pos",pos,"value",value); }
    private static Map<String,Object> obj(Object o) { return Json.asMap(o); }
    private static List<Object> events(Map<String,Object> m,String key) { if(m==null)return null; Map<String,Object> a=obj(m.get(key)); return a==null?null:Json.asList(a.get("events")); }
    private static String str(Map<String,Object> m,String k,String d) { return Json.str(m,k,d); }
    private static double num(Map<String,Object> m,String k,double d) { return Json.num(m,k,d); }
    private static long lng(Map<String,Object> m,String k,long d) { if(m==null)return d; Object v=m.get(k); return v instanceof Number?((Number)v).longValue():d; }
    private static boolean bool(Map<String,Object> m,String k,boolean d) { if(m==null)return d; Object v=m.get(k); return v instanceof Boolean?(Boolean)v:d; }
}
