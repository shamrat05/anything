package dev.fastsearch.android;

import java.net.URI;

public final class BrowserRulesTest {
    private static int count;
    public static void main(String[] args){
        if (args.length == 1 && "--ad-styles".equals(args[0])) {
            String fixture = "##.banner\nexample.com,~safe.example.com##.sponsored\n"
                    + "example.com#@#.banner\n##[data-sample=\"Offer\"]\n##[invalid\n"
                    + "##.after-invalid\n@@||quiet.example.com^$document\n"
                    + "example.com##+js(no-fetch-if)\nexample.com##.bad{color:red}\n"
                    + "@@||generic-off.example.com^$generichide\n"
                    + "@@||specific-off.example.com^$specifichide\n"
                    + "@@||both-off.example.com^$generichide\n@@||both-off.example.com^$specifichide\n"
                    + "@@||invalid.example.com^$generichide,redirect=noop\n"
                    + "~excluded.example.com##.generic-exclusions\n"
                    + "specific-off.example.com#@#.generic-exclusions\n";
            System.out.print(new BrowserAdFilter(fixture).concealAdSlots());
            return;
        }
        for(String url:new String[]{
                "https://example.com", "https://example.com:443/a%20b", "HTTPS://EXAMPLE.COM",
                "https://a.b.express.co.uk/folder/file.zip?file=archive%2Fsample",
                "https://cdn.example.com:443/file?signature=x-y_z&expires=123",
                "https://example.xn--p1ai/", "https://example.com/العربية",
                "https://example.com#section"}){
            check(BrowserRules.https(url)!=null,"accepted ordinary HTTPS URL: "+url);
        }
        for(String url:new String[]{
                null, "", "http://example.com", "https://", "file:///sdcard/secret.txt",
                "content://contacts/people", "intent://example.com/#Intent;scheme=https;end",
                "javascript:alert(1)", "data:text/html,script", "blob:https://example.com/a",
                "https://test@example.com/", "https://example.com@elsewhere.com",
                "https://example.com:444/", "https://example.com:/", "https://example.com:0443/",
                "https://example.com\\@elsewhere.com/", "https://exa%6dple.com", "https:// example.com",
                "https://example.com/a\nb", "https://example.com/\u202eabc",
                "https://[::1]/", "https://127.0.0.1/", "https://192.168.1.1/",
                "https://2130706433/", "https://0x7f000001/", "https://localhost/",
                "https://device.local/", "https://example.internal/", "https://example.invalid/",
                "https://example.com./", "https://xn--.com/", "https://example.123/",
                "https://foo..com/", "https://_host.example.com/", "https://example.com/%xx",
                "https://example.com/"+new String(new char[8192]).replace('\0','a')}){
            check(BrowserRules.https(url)==null,"rejected unsupported address");
        }
        submitted("  example.com  ","https://example.com");
        check("example.com".equals(BrowserRules.homeSuggestion("look up example.com please").getHost()),
                "One embedded domain becomes a web action");
        check(BrowserRules.typedGoogleSearch(BrowserRules.homeSuggestion("blooming orchids")),
                "Natural phrase offers Google");
        check(BrowserRules.homeSuggestion("example.com and example.org")==null
                &&BrowserRules.homeSuggestion("budget.pdf")==null
                &&BrowserRules.homeSuggestion("me@example.com")==null,
                "Ambiguous destinations, filenames and email addresses are not sent to the web");
        BrowserAdFilter filter=new BrowserAdFilter("0.0.0.0 ad.example.net # fixture\n"
                +"||tracker.example.org^\n@@||example.co.uk^\n||site.invalid^$script");
        java.net.URI ordinary=java.net.URI.create("https://example.com");
        check(filter.blocks(java.net.URI.create("https://cdn.ad.example.net/pixel"),ordinary)
                &&filter.blocks(java.net.URI.create("https://tracker.example.org/pixel"),ordinary),
                "Supported ad host formats include hosts-file and basic domain rules");
        check(!filter.blocks(java.net.URI.create("https://ad.example.net/path"),java.net.URI.create("https://ad.example.net"))
                &&!filter.blocks(java.net.URI.create("https://ad.example.net.attacker.org/"),ordinary)
                &&!filter.blocks(java.net.URI.create("https://tracker.example.org/pixel"),
                        java.net.URI.create("https://www.example.co.uk/")),
                "Ad rules honor DNS label boundaries, the page itself and site exceptions");
        check(filter.blocks(java.net.URI.create("https://adserver3.unrelated.net/a"),ordinary)
                &&!filter.blocks(java.net.URI.create("https://ads2.example.com/main-player.js"),ordinary),
                "Likely ad server labels are used for third-party hosts only");
        check(filter.concealAdSlots().contains("[data-ad-slot]")&&filter.concealAdSlots().contains("example.co.uk"),
                "Cosmetic filter includes common slots and configured site exceptions");
        String siteRules="# Fixture\n@@||EXAMPLE.COM^\n@@example.com # repeat\n@@||example.net^\n||tracker.example.org^";
        check(new BrowserAdFilter(siteRules).exceptions().equals(new java.util.TreeSet<>(
                java.util.Arrays.asList("example.com","example.net"))),
                "The site settings list normalizes and deduplicates ad exceptions");
        check(BrowserAdFilter.removeException(siteRules,"example.com").equals(
                "# Fixture\n@@||example.net^\n||tracker.example.org^"),
                "Removing a site exception preserves unrelated rules and comments");
        BrowserAdFilter cosmeticOnly = new BrowserAdFilter("||tracker.example.net^\n"
                + "@@||ordinary.example.com^$generichide\n@@||ordinary.example.com^$specifichide\n"
                + "@@||tracker.example.net^$generichide\n");
        check(cosmeticOnly.blocks(URI.create("https://tracker.example.net/pixel"),
                URI.create("https://ordinary.example.com/")),
                "Cosmetic overrides do not become network request or page exemptions");
        check(cosmeticOnly.exceptions().isEmpty(), "Cosmetic overrides are not whole-site allowlist entries");
        testFilterLists();
        testDenyAllowFilterLists();
        String collisionToken="0123456789ab";
        check(BrowserRules.preferredDownloadName("Episode 12 – 720p.ts",collisionToken).equals("Episode 12 – 720p.ts")
                &&BrowserRules.preferredDownloadName("report.pdf",collisionToken).equals("report.pdf"),
                "Safe original filenames, including Unicode, preserve their spelling");
        check(!BrowserRules.preferredDownloadName("../report.pdf",collisionToken).contains("/")
                &&!BrowserRules.preferredDownloadName("NUL.txt",collisionToken).equals("NUL.txt"),
                "Invalid and reserved names are sanitized");
        String[] typeExamples={"clip.MP4","song.mp3","captions.vtt","photo.jpg","report.pdf","archive.tar.xz",
                "app.apk","download.torrent","file.bin"};
        for(int index=0;index<typeExamples.length;index++){
            String example=typeExamples[index];
            check(BrowserRules.downloadFileType(example)==index+1&&BrowserRules.downloadFileType(example+" (12)")==index+1,
                    "Android's collision suffix preserves download category: "+example);
        }
        check("Untitled (2)".equals(BrowserRules.downloadTypeName("Untitled (2)"))
                &&"clip.mp4 (draft)".equals(BrowserRules.downloadTypeName("clip.mp4 (draft)")),
                "Only the numeric suffix following an extension is normalized");
        submitted("example.com/a%20b?token=one#part","https://example.com/a%20b?token=one#part");
        submitted("example.com/?return=https://other.com/","https://example.com/?return=https://other.com/");
        submitted("example.com:443/page","https://example.com:443/page");
        submitted("example.com:8443/page","https://example.com:8443/page");
        submitted("HTTPS://EXAMPLE.COM:10443","HTTPS://EXAMPLE.COM:10443");
        submitted("  বাংলা weather & C++?  ","https://www.google.com/search?q=%E0%A6%AC%E0%A6%BE%E0%A6%82%E0%A6%B2%E0%A6%BE+weather+%26+C%2B%2B%3F");
        submitted("node.js tutorial","https://www.google.com/search?q=node.js+tutorial");
        submitted("Android 15.1 release","https://www.google.com/search?q=Android+15.1+release");
        submitted("what is .NET","https://www.google.com/search?q=what+is+.NET");
        submitted(".NET learning","https://www.google.com/search?q=.NET+learning");
        submitted("recipe 1.5 cups","https://www.google.com/search?q=recipe+1.5+cups");
        submitted("coffee","https://www.google.com/search?q=coffee");
        for(String refused:new String[]{null," ", "http://example.com/", "https:/example.com",
                "file:///sdcard/private", "intent:myapp", "javascript:alert(1)", "example.com private path", "node.js tutorial https://private.example.com/token",
                "how to open 192.168.1.20", "node.js use local-file.txt", "15.1", "node.js/some path",
                ".net/private", "what is .net@localhost",
                "look at example.com/secret", "user@example.com private", "example.com:abc", "[::1]:8443",
                "example.com:08443", "example.com:65536", "example.com:80", "example.com:", "localhost",
                "device.local:8443", "192.168.1.2:8443", "127.0.0.1", "2130706433:8443", "0x7f000001:8443",
                "example.com/a%zz", "path\\private", "?key", "intranet?token", "2130706433", "0x7f000001", "token=value", "~hidden", "hello\u202eworld",
                "https://example.com@elsewhere.com", "\u0000weather", "bad\nword"}){
            check(BrowserRules.submittedAddress(refused)==null,"blocked without a Google fallback: "+refused);
        }
        check(BrowserRules.browsingHttps("https://example.com:8443")!=null
                &&BrowserRules.https("https://example.com:8443")==null,"browsing port does not loosen downloads");
        java.net.URI portOrigin=BrowserRules.browsingHttps("https://example.com:8443");
        check(BrowserRules.browsingRequest("https://example.com:8443/top",true,null)!=null,"top-level public custom port");
        check(BrowserRules.browsingRequest("https://example.com:8443/asset",false,portOrigin)!=null,
                "custom port page may load its own assets");
        check(BrowserRules.browsingRequest("https://other.com:8443/asset",false,portOrigin)==null
                &&BrowserRules.browsingRequest("https://example.com:9443/asset",false,portOrigin)==null
                &&BrowserRules.browsingRequest("https://example.com:8443/asset",false,null)==null,
                "a regular page cannot make arbitrary custom-port subresource requests");
        check(BrowserRules.publicFileLink("https://example.com/guide.pdf")!=null,"plain HTTPS anchor can open file review");
        for(String anchor:new String[]{"https://example.com/a?token=x","https://example.com/a#fragment",
                "https://example.com:8443/a","https://user@example.com/a","http://example.com/a","file:///a",
                "https://127.0.0.1/a","https://site.local/a"}){
            check(BrowserRules.publicFileLink(anchor)==null,"page link cannot carry credentials/tokens or unsafe origin: "+anchor);
        }
        check(BrowserRules.typedGoogleSearch(BrowserRules.submittedAddress("orchid growers")),
                "only an ordinary submitted Google query is available for review");
        check(BrowserRules.googleVerification(java.net.URI.create("https://www.google.com/sorry/index?continue=hidden")),
                "known Google verification path gets an honest fallback notice");
        for(String unrelated:new String[]{"https://example.com/sorry/index","https://www.google.com.evil.net/sorry",
                "https://www.google.com/sorryx","https://google.com:8443/sorry","https://u@google.com/sorry",
                "http://www.google.com/sorry","https://www.google.com","https://www.google.com/search?q=test"})
            check(!BrowserRules.googleVerification(java.net.URI.create(unrelated)),"not a verified Google interstitial: "+unrelated);
        check(!BrowserRules.typedGoogleSearch(java.net.URI.create("https://www.google.com/search?q=orchid&token=private")),
                "never hand off extra query fields");
        String token="123456abcdef";
        for(String name:new String[]{"../../../private.txt", "/absolute", "content://prefix/folder",
                "hello\u202egnp.exe", "abc\r\nfoo.pdf", "\\folder\\file.zip", "foo.%20", " . . ", ".", "..",
                "文件", new String(new char[520]).replace('\0','A'), null}){
            String actual=BrowserRules.safeName(name,token);
            check(actual.matches("[A-Za-z0-9][ A-Za-z0-9_.-]+")&&!actual.contains("/")&&actual.length()<120,
                    "suggestion cannot break destination directory or add controls");
        }
        check("Report-123456abcdef.pdf".equals(BrowserRules.safeName("Report.pdf",token)),"keep extension and add collision suffix");
        check("download-123456abcdef".equals(BrowserRules.safeName(null,token)),"unnamed response has stable title");
        check(!BrowserRules.safeName("work.jpg",token).equals(BrowserRules.safeName("work.jpg","fedcba123456")),"duplicate suggestions do not reuse filename");
        try{BrowserRules.safeName("doc","../");throw new AssertionError("unsafe token accepted");}
        catch(IllegalArgumentException expected){count++;}
        System.out.println("PASS "+count+" Browser URL and download-name rules");
    }

    private static void testFilterLists() {
        String scoped = "||metrics.example.net/ad/*^$domain=example.com|example.org|~login.example.com";
        String rules = "\ufeff! Fixture list\n[Adblock Plus 2.0]\n"
                + "::1 alt-host.example.net\n" + scoped + "\n"
                + "@@||metrics.example.net/ad/keep.js|$domain=example.com\n"
                + "||example.com/local-ad.js|\n"
                + "|https://exact.example.net/ad.gif|\n"
                + "|https://cases.example.net/AdTag|$match-case\n"
                + "generic-ad-token\n@@||exempt.example.net^$document\n"
                + "||option.example.net^$script\n||option.example.org^$domain=example.com,redirect=fixture\n"
                + "||option.example.com^$domain=bad\n/.*unsafe-filter.*/\n"
                + "custom-css.example.net#$#.blocked{display:none}\n";
        BrowserAdFilter list = new BrowserAdFilter(rules);
        URI page = URI.create("https://example.com/article");
        URI otherPage = URI.create("https://example.org/article");
        URI outOfScope = URI.create("https://www.example.edu/article");
        URI ad = URI.create("https://v2.metrics.example.net/ad/slot-10?ref=1");
        URI kept = URI.create("https://v2.metrics.example.net/ad/keep.js");
        check(list.blocks(URI.create("https://alt-host.example.net/path"), page), "supports IPv6 sink-host entries");
        check(list.blocks(ad,page)&&list.blocks(ad,otherPage)&&!list.blocks(ad,outOfScope),
                "an anchored URL glob obeys multiple source domains");
        check(!list.blocks(ad,URI.create("https://a.login.example.com/article")),
                "a negated source subdomain overrides an included parent domain");
        check(!list.blocks(URI.create("https://metrics.example.net.unrelated.com/ad/slot"),page)
                        &&!list.blocks(URI.create("https://metrics.example.net/article/ad/slot"), page),
                "host-anchored and path-anchored matches do not widen to unrelated URLs");
        check(!list.blocks(kept,page)&&list.blocks(kept,otherPage)
                        &&list.blocks(URI.create(kept + "?v=1"),page),
                "a URL exception is exact, scoped, and takes precedence over a match");
        check(list.blocks(URI.create("https://example.com/local-ad.js"), page)
                        && !list.blocks(URI.create("https://example.com/main-player.js"), page),
                "explicit same-host URL rules still preserve unrelated first-party assets");
        check(list.blocks(URI.create("https://exact.example.net/ad.gif"),page)
                        && !list.blocks(URI.create("https://exact.example.net/ad.gif?extra=1"),page),
                "full URL anchors distinguish an exact path from a URL with extra data");
        check(list.blocks(URI.create("https://cases.example.net/AdTag"),page)
                        && !list.blocks(URI.create("https://cases.example.net/adtag"),page),
                "match-case applies to the literal path");
        check(list.blocks(URI.create("https://unrelated.net/Generic-Ad-Token"),page),
                "unanchored pattern defaults to case-insensitive matching");
        check(!list.blocks(URI.create("https://doubleclick.net/ads"), URI.create("https://exempt.example.net/"))
                        && list.blocks(URI.create("https://exempt.example.net/generic-ad-token"), page),
                "a document exception exempts that page without globally exempting requests to its host");
        check(list.exceptions().contains("exempt.example.net")
                        && !BrowserAdFilter.removeException(rules,"exempt.example.net").contains("$document")
                        && BrowserAdFilter.removeException(rules,"v2.metrics.example.net").contains("/ad/keep.js"),
                "site settings remove only page exceptions and preserve URL-specific exceptions");
        for (String host : new String[]{"option.example.net", "option.example.org", "option.example.com",
                "custom-css.example.net"}) {
            check(!list.blocks(URI.create("https://" + host + "/asset.js"), page),
                    "unsupported options and active filters do not create broader network rules");
        }
        check(!list.blocks(URI.create("https://unrelated.net/unsafe-filter"),page),
                "unrestricted regex filters stay outside the passive rule set");
        testRawFilterLists();
        testDestinationFilterLists();
    }

    private static void testDestinationFilterLists() {
        URI page = URI.create("https://journal.example.com/");
        URI excludedPage = URI.create("https://secure.example.com/");
        URI unrelated = URI.create("https://example.org/");
        BrowserAdFilter network = new BrowserAdFilter(
                "tracked-pixel$to=cdn.example.net|media.example.net|~safe.cdn.example.net,domain=example.com|~secure.example.com\n"
                + "@@||cdn.example.net/tracked-pixel-ok.gif|$from=example.com,to=cdn.example.net\n"
                + "exclude-only-fixture$to=~keep.example.org\n"
                + "/target[0-9]+[.]gif$/$from=example.com,to=cdn.example.net\n"
                + "/without-source-fixture/$to=cdn.example.net\n"
                + "/will-not-match/$to=/literal|ambiguous-boundary-fixture/$domain=example.com\n"
                + "/exactly-escaped\\/$/$domain=example.com,to=cdn.example.net");
        URI picked = URI.create("https://a.cdn.example.net/tracked-pixel.gif");
        check(network.blocks(picked, page) && !network.blocks(picked, excludedPage) && !network.blocks(picked, unrelated),
                "source and destination conditions must both hold");
        check(network.blocks(URI.create("https://media.example.net/tracked-pixel.gif"), page),
                "each included destination is supported");
        check(!network.blocks(URI.create("https://a.safe.cdn.example.net/tracked-pixel.gif"), page)
                        && !network.blocks(URI.create("https://cdn.example.net.example.org/tracked-pixel.gif"), page),
                "excluded children win and matching respects DNS label boundaries");
        check(!network.blocks(URI.create("https://cdn.example.net/tracked-pixel-ok.gif"), page)
                        && network.blocks(URI.create("https://media.example.net/tracked-pixel-ok.gif"), page),
                "a destination-scoped exception never allows a different destination");
        check(network.blocks(URI.create("https://cdn.example.net/exclude-only-fixture"), unrelated)
                        && !network.blocks(URI.create("https://sub.keep.example.org/exclude-only-fixture"), unrelated),
                "exclusion-only destination modifiers still narrow the existing URL pattern");
        check(network.blocks(URI.create("https://cdn.example.net/target7.gif"), page)
                        && !network.blocks(URI.create("https://media.example.net/target7.gif"), page)
                        && !network.blocks(URI.create("https://cdn.example.net/without-source-fixture"), page),
                "raw expressions stay source-scoped and respect destination conditions");
        check(!network.blocks(URI.create("https://cdn.example.net/ambiguous-boundary-fixture"), page),
                "ambiguous slash boundaries cannot move a destination option into a raw regex alternative");
        check(network.blocks(URI.create("https://cdn.example.net/exactly-escaped/"), page)
                        && !network.blocks(URI.create("https://cdn.example.net/exactly-escaped/more"), page),
                "an escaped slash before an end anchor leaves one unambiguous options boundary");

        StringBuilder tooMany = new StringBuilder("to=");
        for (int i=0; i<33; i++) {
            if (i>0) tooMany.append('|');
            tooMany.append("target-").append(i).append(".example.org");
        }
        URI malformedTarget = URI.create("https://target-0.example.org/bounded-destination");
        for (String options : new String[]{"to=", "to=a.example.org|", "to=example.*",
                "to=/[.]example[.]org/","to=https://example.org", "to=target-0.example.org,to=target-0.example.org",
                "to=target-0.example.org,script", "to=target-0.example.org,redirect=fixture", tooMany.toString()}) {
            check(!new BrowserAdFilter("bounded-destination$" + options).blocks(malformedTarget, page),
                    "unsupported destinations or modifiers never widen their URL pattern");
        }
    }

    private static void testDenyAllowFilterLists() {
        URI page = URI.create("https://editor.example.org/");
        URI excluded = URI.create("https://private.editor.example.org/");
        URI other = URI.create("https://another.example.org/");
        URI target = URI.create("https://media.example.net/blocked-part.gif");
        URI exempt = URI.create("https://assets.trusted.example.net/blocked-part.gif");
        String rule = "blocked-part$denyallow=trusted.example.net|cdn.example.net,"
                + "domain=editor.example.org|~private.editor.example.org";
        BrowserAdFilter filter = new BrowserAdFilter(rule);
        check(filter.blocks(target, page) && !filter.blocks(target, excluded) && !filter.blocks(target, other),
                "denyallow requires an included source, and honors excluded source subdomains");
        check(!filter.blocks(exempt, page)
                        && !filter.blocks(URI.create("https://cdn.example.net/blocked-part.gif"), page),
                "denyallow applies only outside the listed destination host trees");
        check(filter.blocks(URI.create("https://trusted.example.net.example.org/blocked-part.gif"), page)
                        && !filter.blocks(URI.create("https://media.example.net/unmatched.gif"), page),
                "denyallow keeps DNS label boundaries and never broadens the URL pattern");
        check(new BrowserAdFilter("||trusted.example.net^\n" + rule).blocks(exempt, page),
                "a denyallow destination does not override default or independent blocking rules");
        check(!new BrowserAdFilter("blocked-part$from=editor.example.org,denyallow=media.example.net")
                .blocks(target, page), "the source alias and option order still work");
        check(new BrowserAdFilter("||media.example.net^\n@@||media.example.net^$domain=editor.example.org,"
                + "denyallow=trusted.example.net").blocks(target, page),
                "denyallow is not accepted on an exception and cannot loosen an existing deny");
        StringBuilder oversized = new StringBuilder("denyallow=");
        for (int i = 0; i < 33; i++) {
            if (i > 0) oversized.append('|');
            oversized.append("target-").append(i).append(".example.net");
        }
        for (String options : new String[]{"denyallow=trusted.example.net", "denyallow=trusted.example.net,domain=~example.com",
                "denyallow=,domain=editor.example.org", "denyallow=~trusted.example.net,domain=editor.example.org",
                "denyallow=example.*,domain=editor.example.org", "denyallow=/domain/,domain=editor.example.org",
                "denyallow=trusted.example.net|,domain=editor.example.org",
                "denyallow=trusted.example.net,denyallow=cdn.example.net,domain=editor.example.org",
                "denyallow=trusted.example.net,to=media.example.net,domain=editor.example.org",
                "to=media.example.net,denyallow=trusted.example.net,domain=editor.example.org",
                "denyallow=trusted.example.net,domain=editor.example.org,redirect=noop",
                oversized + ",domain=editor.example.org"}) {
            check(!new BrowserAdFilter("blocked-part$" + options).blocks(target, page),
                    "malformed or unscoped denyallow does not widen accepted filtering");
        }
    }

    private static void testRawFilterLists() {
        URI page = URI.create("https://example.com/article");
        URI excluded = URI.create("https://a.login.example.com/article");
        URI unrelated = URI.create("https://example.org/article");
        String regex = "/[.]example[.]net\\/banner[0-9]+[.]png$/";
        BrowserAdFilter scoped = new BrowserAdFilter(regex + "$domain=example.com|~login.example.com\n"
                + "@@/[.]example[.]net\\/banner42[.]png$/$from=example.com\n"
                + "/[.]example[.]net\\/Exact[.]gif$/$match-case,domain=example.com\n"
                + "/[.]example[.]net[/]alt\\d+[.]gif$/$domain=example.com\n"
                + "/[.]example[.]net\\/keep[.]gif$/$domain=example.com,redirect=fixture\n"
                + "/literal(?!-excluded)/$domain=example.com\n"
                + "/(follow)\\1/$domain=example.com\n"
                + "/(repeat){4}/$domain=example.com\n"
                + "/(empty)?/$domain=example.com\n"
                + "/(?i:Embed)/$match-case,domain=example.com\n"
                + "/unscoped/$domain=~example.org\n"
                + "/[invalid/$domain=example.com\n"
                + "/asset/legacy.gif");
        URI blocked = URI.create("https://cdn.example.net/BANNER17.png");
        check(scoped.blocks(blocked,page), "a bounded regex supports escaped slashes, anchors and default case folding");
        check(!scoped.blocks(blocked,excluded) && !scoped.blocks(blocked,unrelated),
                "raw regex has explicit include and exclude page scope");
        check(!scoped.blocks(URI.create(blocked+"?variant=2"),page), "regex end anchor sees the full request URL");
        check(!scoped.blocks(URI.create("https://cdn.example.net/banner42.png"),page),
                "scoped regex exceptions take precedence over raw blocking rules");
        check(scoped.blocks(URI.create("https://cdn.example.net/Exact.gif"), page)
                        && !scoped.blocks(URI.create("https://cdn.example.net/exact.gif"),page),
                "raw match-case passes through to RE2/J");
        check(scoped.blocks(URI.create("https://cdn.example.net/alt9.gif"),page),
                "slashes in character classes and digit escapes remain part of the raw expression");
        check(scoped.blocks(URI.create("https://cdn.example.net/asset/legacy.gif"),page),
                "legacy URL globs can begin with a slash");
        for (String path : new String[]{"keep.gif", "literal", "followfollow", "repeatrepeatrepeatrepeat", "empty",
                "EMBED", "unscoped", "invalid"}) {
            check(!scoped.blocks(URI.create("https://cdn.example.net/" + path),page),
                    "unsupported raw syntax, broad rules and modifiers fail closed: " + path);
        }

        StringBuilder limits = new StringBuilder("/marker/$domain=example.com\n");
        for (int i=1; i<=32; i++) limits.append("/pattern-").append(i).append("$/$domain=example.com\n");
        limits.append("/").append(new String(new char[161]).replace('\0','x')).append("/$domain=example.com");
        BrowserAdFilter bounded = new BrowserAdFilter(limits.toString());
        check(bounded.blocks(URI.create("https://cdn.example.net/pattern-31"),page)
                        && !bounded.blocks(URI.create("https://cdn.example.net/pattern-32"),page),
                "raw rule count is bounded separately from plain filters");
        check(!new BrowserAdFilter("/" + new String(new char[161]).replace('\0','x') + "/$domain=example.com")
                        .blocks(URI.create("https://cdn.example.net/" + new String(new char[161]).replace('\0','x')),page),
                "raw expression body length is capped");
        check(bounded.blocks(URI.create("https://cdn.example.net/marker"),page)
                        && !bounded.blocks(URI.create("https://cdn.example.net/marker?" + new String(new char[8192]).replace('\0','x')),page),
                "oversized URLs never reach raw matching");
    }

    private static void submitted(String input,String expected){
        java.net.URI actual=BrowserRules.submittedAddress(input);
        check(actual!=null&&expected.equals(actual.toASCIIString()),"submitted target for "+input+": "+actual);
    }
    private static void check(boolean result,String message){if(!result)throw new AssertionError(message);count++;}
}
