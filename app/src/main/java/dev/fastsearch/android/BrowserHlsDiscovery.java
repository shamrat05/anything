package dev.fastsearch.android;

import org.json.JSONArray;
import org.json.JSONException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

/** Deliberate top-document discovery only, with no page requests or session access. */
final class BrowserHlsDiscovery {
    private static final int MAX=8;
    static final String SCRIPT=
            "(function(){'use strict';if(window!==window.top||location.protocol!=='https:')return [];"
            +"var rows=[],w=document.createTreeWalker(document.documentElement,1),n=w.currentNode;"
            +"function shown(e){var r=e.getBoundingClientRect();if(r.width<=0||r.height<=0)return false;"
            +"for(var i=0;e&&i<32;i++,e=e.parentElement){var s=getComputedStyle(e);"
            +"if(e.hasAttribute('hidden')||e.getAttribute('aria-hidden')==='true'||s.display==='none'"
            +"||s.visibility==='hidden'||s.visibility==='collapse'||Number(s.opacity)===0||s.contentVisibility==='hidden')return false;}"
            +"return !e;}"
            +"function video(e){return !e.mediaKeys&&!e.srcObject&&!/(^|\\s)nodownload(\\s|$)/i.test(e.getAttribute('controlslist')||'')"
            +"&&(e.getAttribute('crossorigin')||'').trim().toLowerCase()!=='use-credentials'&&shown(e);}"
            +"function add(e,which){var a=e.getAttribute(which);if(!a||a.length>2048||/[?#!%\\\\]/.test(a))return;"
            +"if(/(^|\\/)[.]{1,2}(\\/|$)/.test(a)||a.slice(0,2)==='//')return;"
            +"try{var u=new URL(a,document.baseURI);"
            +"if(u.protocol==='https:'&&!u.username&&!u.password&&!u.port&&!u.search&&!u.hash"
            +"&&/^[A-Za-z0-9._~/-]+[.]m3u8$/i.test(u.pathname)&&!u.pathname.includes('//')&&u.href.length<=2048"
            +"&&rows.indexOf(u.href)<0)rows.push(u.href);}catch(ignore){}}"
            +"for(var i=0;n&&i<2048&&rows.length<"+MAX+";i++,n=w.nextNode()){"
            +"if(n.tagName==='VIDEO'&&video(n))add(n,'src');"
            +"else if(n.tagName==='SOURCE'&&n.parentElement&&n.parentElement.tagName==='VIDEO'"
            +"&&!n.hasAttribute('hidden')&&n.getAttribute('aria-hidden')!=='true'"
            +"&&!n.parentElement.hasAttribute('src')&&video(n.parentElement))add(n,'src');"
            +"else if(n.tagName==='A'&&n.hasAttribute('download')&&shown(n))add(n,'href');}"
            +"return rows;})()";

    private BrowserHlsDiscovery(){}
    static List<URI> parse(String evaluation) {
        if(evaluation==null||evaluation.length()>20_000)return Collections.emptyList();
        try{
            JSONArray raw=new JSONArray(evaluation);
            if(raw.length()>MAX)return Collections.emptyList();
            LinkedHashSet<URI> choices=new LinkedHashSet<>();
            for(int i=0;i<raw.length();i++){
                Object object=raw.get(i);
                if(!(object instanceof String)||((String)object).length()>2048)return Collections.emptyList();
                URI candidate=BrowserHlsPlan.candidate((String)object);
                if(candidate!=null)choices.add(candidate);
            }
            return Collections.unmodifiableList(new ArrayList<>(choices));
        }catch(JSONException malformed){return Collections.emptyList();}
    }
}
