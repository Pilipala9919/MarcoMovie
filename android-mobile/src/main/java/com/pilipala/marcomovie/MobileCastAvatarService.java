package com.pilipala.marcomovie;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Mainland-first verified Actor Portrait &amp; iOS-Parity Actor Profile aggregator for Android Mobile.
 *
 * <ul>
 *   <li>Resolves cast &amp; crew HD portraits via Douban subject {@code /credits}, Douban celebrity
 *       search, TMDB verified credits, and entertainment-profession-verified Baidu Baike OpenAPI —
 *       strictly rejecting homonym officials, academics, doctors, executives, and non-human lemmas.
 *   <li>Aggregates full Actor Profile bundles (rotating official HD studio portraits, Chinese-order
 *       Hanyu Pinyin subtitles, structured personal metrics {@code 身份/出生/出生地/毕业院校/身高/体重/血型/星座},
 *       full Chinese biography, and Chinese-role filmography {@code 电影 · 饰 xxx} / {@code 剧集 · 饰 xxx}
 *       sortable by {@code 时间 | 热度 | 评分}).
 *   <li>Hard Privacy Space fuse: when {@code a.privateMode == true}, performs ZERO external network
 *       requests and returns local parsed cast monograms only.
 * </ul>
 */
final class MobileCastAvatarService {
    static final int SORT_TIME = 0;
    static final int SORT_HOT = 1;
    static final int SORT_RATING = 2;

    static final int WORK_CAT_MOVIE = 0;
    static final int WORK_CAT_SERIES = 1;
    static final int WORK_CAT_VARIETY = 2;

    private static final String MOBILE_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15"
                    + " (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1";
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko)"
                    + " Chrome/126.0.0.0 Safari/537.36";
    private static final String DOUBAN_BID = "M9kL2pQ7xR4";

    private static final Pattern ACTOR_SPLIT_RE = Pattern.compile("[,，/、;；|]+");
    private static final Pattern PAREN_ROLE_RE =
            Pattern.compile("\\s*[\\(（\\[【]([^\\)）\\]】]*)[\\)）\\]】]");
    private static final Pattern PAREN_CHAR_EXTRACT_RE =
            Pattern.compile("[\\(（]\\s*(?:饰演|饰|配音|配)\\s*([^\\)）]+)[\\)）]");
    private static final Pattern HTML_TAG_RE = Pattern.compile("<[^>]+>");
    private static final Pattern STYLE_BLOCK_RE =
            Pattern.compile("(?is)<style\\b[^>]*>.*?</style>");
    private static final Pattern SCRIPT_BLOCK_RE =
            Pattern.compile("(?is)<script\\b[^>]*>.*?</script>");
    private static final Pattern CSS_AT_RULE_RE =
            Pattern.compile(
                    "(?is)@(?:media|supports|keyframes|font-face)[^{]*\\{(?:[^{}]|\\{[^{}]*\\})*\\}");
    private static final Pattern CSS_RULE_BLOCK_RE =
            Pattern.compile(
                    "(?:^|[\\s;}])(?:(?:body|html|div|span|p|a|ul|ol|li|img|section|article|header|footer|h[1-6]|\\.[A-Za-z_][A-Za-z0-9_-]*|#[A-Za-z_][A-Za-z0-9_-]*|\\*)(?:[\\s>+~,:A-Za-z0-9_.#()\\[\\]=\"'*-]*?))\\s*\\{[^{}]*?:[^{}]*?\\}");
    private static final Pattern TVBOX_LINK_MARKUP_RE =
            Pattern.compile("(?is)\\[a\\s*=[^\\]]*\\]\\s*([^\\[]+?)\\s*\\[/a\\]");
    private static final Pattern TVBOX_OPEN_TAG_RE = Pattern.compile("(?is)\\[a\\s*=[^\\]]*\\]");
    private static final Pattern TVBOX_CLOSE_TAG_RE = Pattern.compile("(?is)\\[/a\\]");
    private static final Pattern RAW_JSON_OBJ_RE = Pattern.compile("\\{[^{}]*\\}");
    private static final Pattern CITE_REF_RE = Pattern.compile("\\[\\d+(?:-\\d+)?\\]");
    private static final Pattern FOUR_DIGIT_YEAR_RE = Pattern.compile("(19\\d{2}|20\\d{2})");
    private static final Pattern BIO_WORK_ROLE_RE =
            Pattern.compile(
                    "《([^》]{1,22})》[^，。；\\n]{0,18}?(?:饰演|扮演|出演|配音)\\s*([\\u4e00-\\u9fa5·]{2,10})");

    private static final String[] NON_ENTERTAINMENT_DISQUALIFIERS = {
        "厅长", "局长", "书记", "市长", "县长", "区长", "省长", "州长", "镇长", "乡长", "部长", "副部长", "司长", "处长", "科长",
        "政委", "司令", "参谋长", "派出所", "民警", "巡视员", "调研员", "党组", "党委", "人大常委会", "政协主席", "政协副主席", "教授",
        "副教授", "讲师", "博士生导师", "博导", "硕士生导师", "院士", "研究员", "副研究员", "校长", "副校长", "院长", "副院长", "系主任",
        "主任医师", "副主任医师", "主治医师", "董事长", "总经理", "首席执行官", "党委书记", "高级工程师", "注册会计师", "执业律师", "足球运动员",
        "篮球运动员", "乒乓球", "羽毛球", "烈士"
    };

    private static final String[] POSITIVE_ENTERTAINMENT_CUES = {
        "演员", "导演", "编剧", "制片人", "影视", "歌手", "音乐人", "艺人", "主持人",
        "配音", "相声", "小品", "戏剧", "话剧", "京剧", "昆曲", "曲艺", "舞者",
        "电影学院", "戏剧学院", "传媒大学", "艺术学院", "表演系", "导演系"
    };

    private static final String[] GALA_EXCLUDE_KEYWORDS = {
        "春节联欢晚会", "我要上春晚", "直通春晚", "央视春晚", "卫视春晚", "网络春晚", "喜剧春晚",
        "元宵晚会", "元宵喜乐会", "中秋晚会", "跨年晚会", "跨年演唱会", "跨年盛典", "百花迎春",
        "微博之夜", "微博视界大会", "微博电影之夜", "尖叫之夜", "星光大赏", "品质盛典", "国剧盛典",
        "颁奖典礼", "颁奖盛典", "颁奖晚会", "红毯盛典", "演技大赏", "百想艺术大赏", "青龙电影奖"
    };

    private static final String[] MAINLAND_KEYWORDS = {
        "中国大陆", "中国内地", "内地", "大陆", "汉族", "北京", "上海", "天津", "重庆", "河北", "山西", "辽宁", "吉林", "黑龙江",
        "江苏", "浙江", "安徽", "福建", "江西", "山东", "河南", "湖北", "湖南", "广东", "海南", "四川", "贵州", "云南", "陕西",
        "甘肃", "青海", "内蒙古", "广西", "西藏", "宁夏", "新疆", "沈阳", "大连", "长春", "哈尔滨", "南京", "苏州", "杭州", "宁波",
        "合肥", "福州", "厦门", "南昌", "济南", "青岛", "郑州", "武汉", "长沙", "广州", "深圳", "成都", "贵阳", "昆明", "西安",
        "兰州"
    };

    private static final String[] NON_MAINLAND_KEYWORDS = {
        "香港", "澳门", "台湾", "台北", "高雄", "韩国", "首尔", "汉城", "釜山", "日本", "东京", "大阪", "京都", "美国", "英国",
        "法国", "德国", "加拿大", "澳大利亚", "俄罗斯", "意大利", "西班牙", "泰国", "曼谷", "新加坡", "马来西亚", "印度"
    };

    private static final Map<String, String> COMPOUND_SURNAMES = new HashMap<>();
    private static final Map<Character, String> POLYPHONIC_SURNAMES = new HashMap<>();

    static {
        COMPOUND_SURNAMES.put("欧阳", "Ouyang");
        COMPOUND_SURNAMES.put("上官", "Shangguan");
        COMPOUND_SURNAMES.put("司马", "Sima");
        COMPOUND_SURNAMES.put("东方", "Dongfang");
        COMPOUND_SURNAMES.put("独孤", "Dugu");
        COMPOUND_SURNAMES.put("南宫", "Nangong");
        COMPOUND_SURNAMES.put("夏侯", "Xiahou");
        COMPOUND_SURNAMES.put("诸葛", "Zhuge");
        COMPOUND_SURNAMES.put("皇甫", "Huangfu");
        COMPOUND_SURNAMES.put("公孙", "Gongsun");
        COMPOUND_SURNAMES.put("慕容", "Murong");
        COMPOUND_SURNAMES.put("长孙", "Zhangsun");
        COMPOUND_SURNAMES.put("宇文", "Yuwen");
        COMPOUND_SURNAMES.put("司徒", "Situ");
        COMPOUND_SURNAMES.put("轩辕", "Xuanyuan");
        COMPOUND_SURNAMES.put("令狐", "Linghu");

        POLYPHONIC_SURNAMES.put('单', "Shan");
        POLYPHONIC_SURNAMES.put('仇', "Qiu");
        POLYPHONIC_SURNAMES.put('区', "Ou");
        POLYPHONIC_SURNAMES.put('查', "Zha");
        POLYPHONIC_SURNAMES.put('解', "Xie");
        POLYPHONIC_SURNAMES.put('朴', "Piao");
        POLYPHONIC_SURNAMES.put('曾', "Zeng");
        POLYPHONIC_SURNAMES.put('任', "Ren");
        POLYPHONIC_SURNAMES.put('沈', "Shen");
        POLYPHONIC_SURNAMES.put('华', "Hua");
        POLYPHONIC_SURNAMES.put('乐', "Yue");
        POLYPHONIC_SURNAMES.put('盖', "Ge");
        POLYPHONIC_SURNAMES.put('纪', "Ji");
        POLYPHONIC_SURNAMES.put('佘', "She");
        POLYPHONIC_SURNAMES.put('阚', "Kan");
        POLYPHONIC_SURNAMES.put('翟', "Zhai");
        POLYPHONIC_SURNAMES.put('覃', "Qin");
        POLYPHONIC_SURNAMES.put('燕', "Yan");
        POLYPHONIC_SURNAMES.put('柏', "Bai");
        POLYPHONIC_SURNAMES.put('缪', "Miao");
        POLYPHONIC_SURNAMES.put('晁', "Chao");
    }

    static final class CastMember {
        final String name;
        final String role;
        final String avatarUrl;
        final String doubanCelebrityId;
        final int tmdbPersonId;

        CastMember(
                String name,
                String role,
                String avatarUrl,
                String doubanCelebrityId,
                int tmdbPersonId) {
            this.name = name == null ? "" : name.trim();
            this.role = role == null ? "" : role.trim();
            this.avatarUrl = avatarUrl == null ? "" : avatarUrl.trim();
            this.doubanCelebrityId = doubanCelebrityId == null ? "" : doubanCelebrityId.trim();
            this.tmdbPersonId = Math.max(0, tmdbPersonId);
        }

        CastMember withResolved(
                String nextRole, String nextAvatar, String nextDoubanId, int nextTmdbId) {
            return new CastMember(
                    name,
                    (nextRole != null && !nextRole.isEmpty()) ? nextRole : role,
                    (nextAvatar != null && !nextAvatar.isEmpty()) ? nextAvatar : avatarUrl,
                    (nextDoubanId != null && !nextDoubanId.isEmpty())
                            ? nextDoubanId
                            : doubanCelebrityId,
                    nextTmdbId > 0 ? nextTmdbId : tmdbPersonId);
        }
    }

    static final class ActorHeroPhoto {
        final String url;
        final int width;
        final int height;
        final String source;
        final double qualityBonus;

        ActorHeroPhoto(String url, int width, int height, String source, double qualityBonus) {
            this.url = url == null ? "" : url.trim();
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
            this.source = source == null ? "portrait" : source;
            this.qualityBonus = qualityBonus;
        }

        boolean isOfficialStudio() {
            return "tmdb-profile".equals(source)
                    || "douban-official".equals(source)
                    || "baike-official".equals(source);
        }

        double aspectRatio() {
            if (width > 0 && height > 0) {
                return (double) width / (double) height;
            }
            return (source.contains("tagged") || source.contains("still")) ? 1.778 : 0.68;
        }
    }

    static final class ActorWorkItem {
        final String id;
        final String title;
        final String roleText;
        final String posterUrl;
        final String year;
        final String releaseDate;
        final double popularity;
        final double rating;
        final int category;

        ActorWorkItem(
                String id,
                String title,
                String roleText,
                String posterUrl,
                String year,
                String releaseDate,
                double popularity,
                double rating,
                int category) {
            this.id = id == null ? "" : id;
            this.title = title == null ? "" : title.trim();
            this.roleText = roleText == null ? "" : roleText.trim();
            this.posterUrl = posterUrl == null ? "" : posterUrl.trim();
            this.year = year == null ? "" : year.trim();
            this.releaseDate = releaseDate == null ? "" : releaseDate.trim();
            this.popularity = popularity;
            this.rating = rating;
            this.category = category;
        }

        String formattedSubtitle() {
            return formatWorkCardSubtitle(category, roleText);
        }
    }

    static final class ActorProfileDetail {
        final String actorName;
        final String foreignSubtitle;
        final String profession;
        final String birthday;
        final String birthplace;
        final String almaMater;
        final String height;
        final String weight;
        final String measurements;
        final String bloodType;
        final String constellation;
        final String mbti;
        final String biography;
        final String avatarUrl;
        final List<ActorHeroPhoto> heroPhotos;
        final List<ActorWorkItem> works;

        ActorProfileDetail(
                String actorName,
                String foreignSubtitle,
                String profession,
                String birthday,
                String birthplace,
                String almaMater,
                String height,
                String weight,
                String measurements,
                String bloodType,
                String constellation,
                String mbti,
                String biography,
                String avatarUrl,
                List<ActorHeroPhoto> heroPhotos,
                List<ActorWorkItem> works) {
            this.actorName = actorName == null ? "" : actorName.trim();
            this.foreignSubtitle = foreignSubtitle == null ? "" : foreignSubtitle.trim();
            this.profession = profession == null ? "" : profession.trim();
            this.birthday = birthday == null ? "" : birthday.trim();
            this.birthplace = birthplace == null ? "" : birthplace.trim();
            this.almaMater = almaMater == null ? "" : almaMater.trim();
            this.height = height == null ? "" : height.trim();
            this.weight = weight == null ? "" : weight.trim();
            this.measurements = measurements == null ? "" : measurements.trim();
            this.bloodType = bloodType == null ? "" : bloodType.trim();
            String inferredConst =
                    (constellation == null || constellation.trim().isEmpty())
                            ? inferConstellation(this.birthday)
                            : constellation.trim();
            this.constellation = inferredConst;
            this.mbti = mbti == null ? "" : mbti.trim();
            this.biography = biography == null ? "" : biography.trim();
            this.avatarUrl = avatarUrl == null ? "" : avatarUrl.trim();
            this.heroPhotos =
                    heroPhotos == null
                            ? Collections.<ActorHeroPhoto>emptyList()
                            : Collections.unmodifiableList(new ArrayList<>(heroPhotos));
            this.works =
                    works == null
                            ? Collections.<ActorWorkItem>emptyList()
                            : Collections.unmodifiableList(new ArrayList<>(works));
        }
    }

    interface CastCallback {
        void onCastResolved(List<CastMember> members);
    }

    interface ProfileCallback {
        void onProfileResolved(ActorProfileDetail detail);
    }

    interface ProgressiveProfileCallback {
        void onProfileUpdate(ActorProfileDetail detail, boolean isFinal);
    }

    interface BitmapReadyCallback {
        void onBitmapReady(Bitmap bitmap);
    }

    private static final Map<String, List<CastMember>> CAST_CACHE =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, List<CastMember>>(64, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, List<CastMember>> eldest) {
                            return size() > 160;
                        }
                    });

    private static final Map<String, CastMember> ACTOR_PORTRAIT_CACHE =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, CastMember>(128, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, CastMember> eldest) {
                            return size() > 420;
                        }
                    });

    private static final Map<String, ActorProfileDetail> PROFILE_CACHE =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, ActorProfileDetail>(32, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, ActorProfileDetail> eldest) {
                            return size() > 64;
                        }
                    });

    private static final Map<String, List<String>> SHOWN_HERO_HISTORY =
            Collections.synchronizedMap(new HashMap<String, List<String>>());
    private static final Random HERO_RANDOM = new Random();

    private static volatile OkHttpClient sHttpClient;
    private static final ExecutorService CAST_POOL = newDaemonPool(3, "marco-cast-avatar");
    private static final ExecutorService ACTOR_PROFILE_POOL = newDaemonPool(4, "marco-actor-prof");
    private static final ExecutorService PORTRAIT_IMG_POOL = newDaemonPool(3, "marco-actor-img");
    private static final long PROFILE_DISK_TTL_MS = 3L * 24L * 3600L * 1000L;
    private static final long PROFILE_HARD_BUDGET_MS = 3600L;

    private MobileCastAvatarService() {}

    private static ExecutorService newDaemonPool(int maxThreads, final String name) {
        ThreadPoolExecutor pool =
                new ThreadPoolExecutor(
                        maxThreads,
                        maxThreads,
                        25L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<Runnable>(),
                        r -> {
                            Thread t = new Thread(r, name);
                            t.setDaemon(true);
                            t.setPriority(Thread.MIN_PRIORITY + 1);
                            return t;
                        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static OkHttpClient httpClient() {
        OkHttpClient existing = sHttpClient;
        if (existing != null) return existing;
        synchronized (MobileCastAvatarService.class) {
            if (sHttpClient != null) return sHttpClient;
            try {
                Cms.ensureApi23RootTrust();
            } catch (Throwable ignored) {
            }
            sHttpClient =
                    new OkHttpClient.Builder()
                            .connectTimeout(2600, TimeUnit.MILLISECONDS)
                            .readTimeout(3600, TimeUnit.MILLISECONDS)
                            .callTimeout(5200, TimeUnit.MILLISECONDS)
                            .connectionPool(new ConnectionPool(12, 2, TimeUnit.MINUTES))
                            .build();
            return sHttpClient;
        }
    }

    // =========================================================================
    // 1. Pure-JVM Parsers, Verifiers & Formatters
    // =========================================================================

    /**
     * Unwraps TVBox / CatVod clickable cast markup (e.g. {@code
     * [a=cr:{"id":"娄烨","name":"娄烨","type":"{pg}"}/]娄烨[/a]}) into plain comma-separated human
     * names before splitting, preventing JSON keys/braces from shredding into bogus cast cards.
     */
    static String sanitizeRawCastMarkup(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw;
        if (s.indexOf('[') >= 0 || s.indexOf('{') >= 0 || s.indexOf('<') >= 0) {
            s = HTML_TAG_RE.matcher(s).replaceAll(" ");
            s = TVBOX_LINK_MARKUP_RE.matcher(s).replaceAll(",$1,");
            s = TVBOX_OPEN_TAG_RE.matcher(s).replaceAll(",");
            s = TVBOX_CLOSE_TAG_RE.matcher(s).replaceAll(",");
            s = RAW_JSON_OBJ_RE.matcher(s).replaceAll(",");
        }
        return s.replaceAll("[,，]{2,}", ",").trim();
    }

    private static boolean containsMalformedCastChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{' || c == '}' || c == '[' || c == ']' || c == '"' || c == '=' || c == ':'
                    || c == '<' || c == '>' || c == '\\') {
                return true;
            }
        }
        return false;
    }

    private static boolean containsLetterOrCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '\u4e00' && c <= '\u9fff')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || Character.isLetter(c)) {
                return true;
            }
        }
        return false;
    }

    private static final Pattern UNPAREN_INLINE_ROLE_RE =
            Pattern.compile(
                    "\\s+(?:饰演|饰|扮演|配音)(?:[:：\\s]+)([^,，/、;；\\(（\\[【]{1,16})$");
    private static final Pattern TRAILING_LATIN_AFTER_CJK_RE =
            Pattern.compile("^([\\u4e00-\\u9fff·•]{2,12})\\s+[A-Za-z][A-Za-z.\\s'-]{1,28}$");

    static String normalizeActorDisplayName(String rawToken, String[] roleOut) {
        if (rawToken == null) return "";
        String t =
                rawToken.replace('\u3000', ' ')
                        .replaceAll("[\\u200B-\\u200F\\uFEFF]", "")
                        .trim();
        if (t.isEmpty()) return "";
        Matcher rm = PAREN_ROLE_RE.matcher(t);
        if (rm.find()) {
            String inner = rm.group(1) == null ? "" : rm.group(1).trim();
            if (roleOut != null
                    && roleOut.length > 0
                    && (roleOut[0] == null || roleOut[0].isEmpty())
                    && (inner.startsWith("饰")
                            || inner.startsWith("饰演")
                            || inner.startsWith("扮演")
                            || inner.startsWith("主演")
                            || inner.startsWith("导演")
                            || inner.startsWith("配音"))) {
                roleOut[0] = sanitizeChineseWorkRole(inner, false);
            }
        }
        String cleanName = PAREN_ROLE_RE.matcher(t).replaceAll("").trim();
        Matcher um = UNPAREN_INLINE_ROLE_RE.matcher(cleanName);
        if (um.find()) {
            String rText = um.group(1) == null ? "" : um.group(1).trim();
            if (roleOut != null
                    && roleOut.length > 0
                    && (roleOut[0] == null || roleOut[0].isEmpty())
                    && !rText.isEmpty()) {
                roleOut[0] = sanitizeChineseWorkRole("饰 " + rText, false);
            }
            cleanName = cleanName.substring(0, um.start()).trim();
        }
        Matcher lm = TRAILING_LATIN_AFTER_CJK_RE.matcher(cleanName);
        if (lm.matches()) {
            cleanName = lm.group(1).trim();
        }
        cleanName =
                cleanName
                        .replace('•', '·')
                        .replaceAll("\\s*·\\s*", "·")
                        .replaceAll("\\s{2,}", " ")
                        .trim();
        return cleanName;
    }

    static String canonicalActorKey(String rawName) {
        String clean = normalizeActorDisplayName(rawName, null);
        if (clean.isEmpty()) return "";
        if (containsCjk(clean)) {
            return clean.replace(" ", "").replace("·", "");
        }
        return clean.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    private static String mergeCastRoles(String existingRole, String incomingRole) {
        String a = existingRole == null ? "" : existingRole.trim();
        String b = incomingRole == null ? "" : incomingRole.trim();
        if (a.isEmpty() || "主演".equals(a) || "演员".equals(a)) {
            return b.isEmpty() ? a : b;
        }
        if (b.isEmpty() || "主演".equals(b) || "演员".equals(b) || a.equals(b)) {
            return a;
        }
        if ("导演".equals(a) && b.startsWith("饰 ") && !a.contains("饰 ")) {
            return "导演 / " + b;
        }
        if ("导演".equals(b) && a.startsWith("饰 ") && !a.contains("导演")) {
            return "导演 / " + a;
        }
        return a;
    }

    static List<CastMember> parseRawActors(String raw, String defaultRole) {
        if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
        String sanitized = sanitizeRawCastMarkup(raw);
        if (sanitized.isEmpty()) return Collections.emptyList();
        String[] parts = ACTOR_SPLIT_RE.split(sanitized);
        List<CastMember> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String fallbackRole = (defaultRole == null || defaultRole.isEmpty()) ? "主演" : defaultRole;
        for (String token : parts) {
            if (token == null) continue;
            String t = token.trim();
            if (t.isEmpty()) continue;
            String[] roleHolder = new String[] {""};
            String cleanName = normalizeActorDisplayName(t, roleHolder);
            String extractedRole = roleHolder[0];
            if (cleanName.isEmpty()
                    || cleanName.length() > 28
                    || containsMalformedCastChars(cleanName)
                    || !containsLetterOrCjk(cleanName)
                    || "未知".equals(cleanName)
                    || "内详".equals(cleanName)
                    || "暂无".equals(cleanName)
                    || "佚名".equals(cleanName)
                    || "N/A".equalsIgnoreCase(cleanName)) {
                continue;
            }
            String key = canonicalActorKey(cleanName);
            if (!key.isEmpty() && seen.add(key)) {
                out.add(
                        new CastMember(
                                cleanName,
                                extractedRole.isEmpty() ? fallbackRole : extractedRole,
                                "",
                                "",
                                0));
                if (out.size() >= 20) break;
            }
        }
        return out;
    }

    static List<CastMember> buildCombinedSeedCast(
            String rawDirector, String rawActors, List<TmdbService.CastCredit> tmdbCredits) {
        List<CastMember> out = new ArrayList<>();
        Map<String, Integer> indexByKey = new HashMap<>();
        for (CastMember d : parseRawActors(rawDirector, "导演")) {
            String key = canonicalActorKey(d.name);
            if (!key.isEmpty() && !indexByKey.containsKey(key)) {
                indexByKey.put(key, out.size());
                out.add(d);
            }
        }
        for (CastMember a : parseRawActors(rawActors, "主演")) {
            String key = canonicalActorKey(a.name);
            if (key.isEmpty()) continue;
            Integer existingIdx = indexByKey.get(key);
            if (existingIdx != null) {
                CastMember prev = out.get(existingIdx);
                out.set(
                        existingIdx,
                        prev.withResolved(
                                mergeCastRoles(prev.role, a.role),
                                prev.avatarUrl,
                                prev.doubanCelebrityId,
                                prev.tmdbPersonId));
            } else {
                indexByKey.put(key, out.size());
                out.add(a);
                if (out.size() >= 20) break;
            }
        }
        if (tmdbCredits != null) {
            for (TmdbService.CastCredit tc : tmdbCredits) {
                if (tc == null || tc.name.isEmpty()) continue;
                String cleanTcName = normalizeActorDisplayName(tc.name, null);
                String key = canonicalActorKey(cleanTcName);
                if (key.isEmpty()) continue;
                String normUrl = normalizePortraitUrl(tc.profileUrl);
                String cleanRole =
                        "导演".equals(tc.role) ? "导演" : sanitizeChineseWorkRole(tc.role, false);
                Integer existingIdx = indexByKey.get(key);
                if (existingIdx != null) {
                    CastMember prev = out.get(existingIdx);
                    String nextRole = mergeCastRoles(prev.role, cleanRole);
                    String nextAvatar = !normUrl.isEmpty() ? normUrl : prev.avatarUrl;
                    out.set(existingIdx, prev.withResolved(nextRole, nextAvatar, "", tc.personId));
                } else if (out.size() < 20) {
                    indexByKey.put(key, out.size());
                    out.add(
                            new CastMember(
                                    cleanTcName.isEmpty() ? tc.name : cleanTcName,
                                    cleanRole,
                                    normUrl,
                                    "",
                                    tc.personId));
                }
            }
        }
        return out;
    }

    static String normalizePortraitUrl(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        if (u.isEmpty()) return "";
        if (u.startsWith("//")) u = "https:" + u;
        String lower = u.toLowerCase(Locale.ROOT);
        if (lower.contains("celebrity-default")
                || lower.contains("personage-default")
                || lower.contains("user_normal.jpg")
                || lower.contains("default_avatar")
                || lower.contains("subject_default")
                || lower.contains("movie_default")) {
            return "";
        }
        if (lower.contains("doubanio.com")) {
            u =
                    u.replaceAll(
                            "https?://(?:img[4-9]|qnmob\\d*-sign)\\.doubanio\\.com/",
                            "https://img3.doubanio.com/");
            if (u.startsWith("http://")) u = "https://" + u.substring(7);
            if (u.toLowerCase(Locale.ROOT).endsWith(".webp")) {
                u = u.substring(0, u.length() - 5) + ".jpg";
            }
        } else if (lower.contains("bcebos.com")) {
            if (u.startsWith("http://")) u = "https://" + u.substring(7);
        }
        return u;
    }

    static String upgradeToHdPhotoUrl(String raw, boolean forHero) {
        String u = normalizePortraitUrl(raw);
        if (u.isEmpty()) return "";
        String lower = u.toLowerCase(Locale.ROOT);
        if (lower.contains("image.tmdb.org/t/p/")
                || lower.contains("/t/p/w")
                || lower.contains("/t/p/h")) {
            String target = forHero ? "/t/p/original/" : "/t/p/w300/";
            String[] tokens = {
                "/t/p/w92/", "/t/p/w154/", "/t/p/w185/", "/t/p/w300/",
                "/t/p/w342/", "/t/p/w500/", "/t/p/w780/", "/t/p/h632/"
            };
            for (String tok : tokens) {
                if (u.contains(tok)) {
                    return u.replace(tok, target);
                }
            }
            return u;
        }
        if (lower.contains("doubanio.com")) {
            String personTarget =
                    forHero ? "/view/personage/raw/public/" : "/view/personage/m/public/";
            String celebTarget =
                    forHero ? "/view/celebrity/l/public/" : "/view/celebrity/m/public/";
            u =
                    u.replace("/view/personage/s/public/", personTarget)
                            .replace("/view/personage/m/public/", personTarget)
                            .replace("/view/personage/small/public/", personTarget)
                            .replace("/view/personage/medium/public/", personTarget)
                            .replace("/view/personage/s_ratio_celebrity/public/", personTarget)
                            .replace("/view/celebrity/s/public/", celebTarget)
                            .replace("/view/celebrity/m/public/", celebTarget)
                            .replace("/view/celebrity/small/public/", celebTarget)
                            .replace("/view/celebrity/medium/public/", celebTarget)
                            .replace("/view/celebrity/s_ratio_celebrity/public/", celebTarget)
                            .replace("/view/photo/s/public/", "/view/photo/l/public/")
                            .replace("/view/photo/m/public/", "/view/photo/l/public/")
                            .replace("/view/photo/sqxs/public/", "/view/photo/l/public/")
                            .replace("/view/photo/thumb/public/", "/view/photo/l/public/");
            if (forHero && u.contains("/view/personage/l/public/")) {
                u = u.replace("/view/personage/l/public/", "/view/personage/raw/public/");
            }
            return u;
        }
        if (lower.contains("bcebos.com/pic/")) {
            int q = u.indexOf('?');
            if (q > 0) u = u.substring(0, q);
            return u;
        }
        return u;
    }

    static String cleanHtmlText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = STYLE_BLOCK_RE.matcher(raw).replaceAll(" ");
        s = SCRIPT_BLOCK_RE.matcher(s).replaceAll(" ");
        s = HTML_TAG_RE.matcher(s).replaceAll("");
        s = CITE_REF_RE.matcher(s).replaceAll("");
        s =
                s.replace("&nbsp;", " ")
                        .replace("&amp;", "&")
                        .replace("&quot;", "\"")
                        .replace("&#39;", "'")
                        .replace("&lt;", "<")
                        .replace("&gt;", ">");
        if (s.indexOf('{') >= 0 && s.indexOf('}') >= 0) {
            s = CSS_AT_RULE_RE.matcher(s).replaceAll(" ");
            for (int pass = 0; pass < 4; pass++) {
                String next = CSS_RULE_BLOCK_RE.matcher(s).replaceAll(" ");
                if (next.equals(s)) break;
                s = next;
            }
        }
        s = s.replaceAll("[ \\t\\x0B\\f\\r]+", " ").replaceAll(" *\\n+ *", "\n");
        return s.trim();
    }

    static boolean isVerifiedEntertainmentBaikePayload(JSONObject obj, String expectedName) {
        if (obj == null || expectedName == null) return false;
        String cleanExpected = expectedName.trim();
        if (cleanExpected.isEmpty()) return false;
        String title = cleanHtmlText(obj.optString("title", ""));
        if (!cleanExpected.equals(title)) return false;

        String desc = cleanHtmlText(obj.optString("desc", ""));
        String abs = cleanHtmlText(obj.optString("abstract", ""));
        String absIntro = abs.length() > 160 ? abs.substring(0, 160) : abs;

        StringBuilder occSb = new StringBuilder();
        boolean hasWorksCard = false;
        boolean hasAgencyOrArtSchool = false;
        JSONArray cards = obj.optJSONArray("card");
        if (cards != null) {
            for (int i = 0; i < cards.length(); i++) {
                JSONObject c = cards.optJSONObject(i);
                if (c == null) continue;
                String k = cleanHtmlText(c.optString("name", "")).replace("　", "").replace(" ", "");
                String joined = joinJsonValueArray(c.optJSONArray("value"));
                if (joined.isEmpty()) continue;
                if (k.contains("职业") || k.contains("职务") || k.contains("身份")) {
                    if (occSb.length() > 0) occSb.append(' ');
                    occSb.append(joined);
                }
                if (k.contains("代表作品") || k.contains("主要作品") || k.contains("影视作品")) {
                    hasWorksCard = true;
                }
                if (k.contains("经纪公司")) {
                    hasAgencyOrArtSchool = true;
                }
                if (k.contains("毕业院校")
                        && (joined.contains("电影")
                                || joined.contains("戏剧")
                                || joined.contains("艺术")
                                || joined.contains("传媒")
                                || joined.contains("音乐")
                                || joined.contains("表演"))) {
                    hasAgencyOrArtSchool = true;
                }
            }
        }
        String occText = occSb.toString();
        String shortIntro = absIntro.length() > 72 ? absIntro.substring(0, 72) : absIntro;
        String primaryIdentity = desc + " " + occText + " " + shortIntro;
        boolean hasPositive = false;
        for (String cue : POSITIVE_ENTERTAINMENT_CUES) {
            if (primaryIdentity.contains(cue)) {
                hasPositive = true;
                break;
            }
        }
        for (String disq : NON_ENTERTAINMENT_DISQUALIFIERS) {
            if (!hasPositive
                    && (desc.contains(disq)
                            || occText.contains(disq)
                            || (absIntro.contains("现任") && absIntro.contains(disq)))) {
                return false;
            }
        }
        String[] nonPerson = {"芭蕾舞剧", "小说", "歌曲", "专辑", "电视剧", "动画", "漫画", "游戏角色", "虚拟角色"};
        for (String np : nonPerson) {
            if (desc.contains(np)
                    && !desc.contains("演员")
                    && !desc.contains("导演")
                    && !desc.contains("歌手")) {
                return false;
            }
        }
        if (hasPositive || hasAgencyOrArtSchool) return true;
        return hasWorksCard
                && (abs.contains("饰演")
                        || abs.contains("参演")
                        || abs.contains("主演")
                        || abs.contains("出演")
                        || abs.contains("执导")
                        || abs.contains("配音"));
    }

    static List<CastMember> parseDoubanCreditsJson(String jsonText) {
        if (jsonText == null || !jsonText.trim().startsWith("{")) return Collections.emptyList();
        try {
            JSONObject root = new JSONObject(jsonText);
            List<CastMember> out = new ArrayList<>();
            Set<String> seen = new HashSet<>();

            JSONArray flatItems = root.optJSONArray("items");
            if (flatItems != null) {
                for (int i = 0; i < flatItems.length() && out.size() < 16; i++) {
                    appendDoubanCreditObject(flatItems.optJSONObject(i), "主演", seen, out);
                }
            }
            JSONArray grouped = root.optJSONArray("credits");
            if (grouped != null && out.size() < 16) {
                for (int s = 0; s < grouped.length() && out.size() < 16; s++) {
                    JSONObject sec = grouped.optJSONObject(s);
                    if (sec == null) continue;
                    String secTitle = sec.optString("title", "").trim();
                    JSONArray celebs = sec.optJSONArray("celebrities");
                    if (celebs == null) continue;
                    for (int i = 0; i < celebs.length() && out.size() < 16; i++) {
                        appendDoubanCreditObject(
                                celebs.optJSONObject(i),
                                secTitle.isEmpty() ? "主演" : secTitle,
                                seen,
                                out);
                    }
                }
            }
            return out;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static void appendDoubanCreditObject(
            JSONObject raw, String defaultRole, Set<String> seen, List<CastMember> out) {
        if (raw == null) return;
        String rawName = raw.optString("name", "").trim();
        String name = normalizeActorDisplayName(rawName, null);
        String key = canonicalActorKey(name);
        if (name.isEmpty() || key.isEmpty()) return;
        if (!seen.add(key)) {
            return;
        }

        String rawRole = raw.optString("character", "").trim();
        if (rawRole.isEmpty()) {
            JSONArray roles = raw.optJSONArray("roles");
            if (roles != null && roles.length() > 0) {
                rawRole = roles.optString(0, "").trim();
            }
        }
        boolean isCrew =
                defaultRole.contains("导演")
                        || rawRole.contains("导演")
                        || rawRole.toLowerCase(Locale.ROOT).contains("director");
        String cleanRole =
                isCrew
                        ? "导演"
                        : sanitizeChineseWorkRole(rawRole.isEmpty() ? defaultRole : rawRole, false);

        String avatar = "";
        JSONObject avObj = raw.optJSONObject("avatar");
        if (avObj != null) {
            avatar = avObj.optString("large", "").trim();
            if (avatar.isEmpty()) avatar = avObj.optString("normal", "").trim();
            if (avatar.isEmpty()) avatar = avObj.optString("small", "").trim();
        }
        if (avatar.isEmpty()) {
            avatar = raw.optString("cover_url", "").trim();
        }
        avatar = upgradeToHdPhotoUrl(avatar, false);

        String celebId = raw.optString("id", "").trim();
        if (celebId.isEmpty()) {
            String uri = raw.optString("uri", "");
            int slash = uri.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < uri.length()) {
                String tail = uri.substring(slash + 1).replaceAll("\\D+", "");
                if (!tail.isEmpty()) celebId = tail;
            }
        }
        out.add(new CastMember(name, cleanRole, avatar, celebId, 0));
    }

    static String sanitizeChineseWorkRole(String rawRole, boolean isCrew) {
        if (rawRole == null || rawRole.trim().isEmpty()) {
            return isCrew ? "主创" : "主演";
        }
        String trimmed = rawRole.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (isCrew) {
            if (lower.contains("director") || trimmed.contains("导演")) return "导演";
            if (lower.contains("writer") || lower.contains("screenplay") || trimmed.contains("编剧"))
                return "编剧";
            if (lower.contains("producer") || trimmed.contains("制片")) return "制片人";
        }
        if (trimmed.contains("- 自己")
                || "自己".equals(trimmed)
                || "本人".equals(trimmed)
                || "self".equals(lower)
                || lower.startsWith("self ")
                || lower.contains("himself")
                || lower.contains("herself")) {
            return "本人";
        }

        boolean isVoice = trimmed.contains("配音") || lower.contains("(voice)");
        String working = trimmed;
        Matcher pm = PAREN_CHAR_EXTRACT_RE.matcher(working);
        if (pm.find()) {
            String whole = pm.group(0);
            if (whole.contains("配") && !whole.contains("饰")) isVoice = true;
            working = pm.group(1) == null ? "" : pm.group(1).trim();
        } else {
            if ("演员".equals(working) || "主演".equals(working) || "参演作品".equals(working)) {
                return "主演";
            }
            if ("导演".equals(working) || working.contains("总导演")) return "导演";
            if ("编剧".equals(working)) return "编剧";
            if ("制片人".equals(working) || "制片".equals(working)) return "制片人";
            if ("配音".equals(working)) return "配音";
            working =
                    working.replaceFirst("^(?:演员|主演)?\\s*(?:饰演|饰|扮演)\\s*", "")
                            .replaceFirst("^配音\\s*", "")
                            .trim();
        }

        // Strip parenthetical chunks without CJK
        Matcher parenAll = PAREN_ROLE_RE.matcher(working);
        StringBuffer sb = new StringBuffer();
        while (parenAll.find()) {
            String inside = parenAll.group(1);
            if (containsCjk(inside)) {
                parenAll.appendReplacement(sb, Matcher.quoteReplacement(parenAll.group(0)));
            } else {
                parenAll.appendReplacement(sb, "");
            }
        }
        parenAll.appendTail(sb);
        working = sb.toString();

        String[] segs = working.split("[/,，、;；]+");
        List<String> valid = new ArrayList<>(2);
        for (String seg : segs) {
            String s =
                    seg.replaceAll("[A-Za-z]{2,}(?:['\\-][A-Za-z]+)*", "")
                            .replaceAll("[\\(（\\[【]\\s*[\\)）\\]】]", "")
                            .replaceAll("\\s{2,}", " ")
                            .replaceAll("^[-·:：\"'“”‘’\\s]+|[-·:：\"'“”‘’\\s]+$", "")
                            .trim();
            if (s.endsWith("一角") && s.length() > 2) {
                s = s.substring(0, s.length() - 2).trim();
            }
            s =
                    s.replaceFirst(
                                    "^(?:在剧中|在片中|剧中|片中)?(?:饰演|扮演|出演)?(?:第一)?(?:女主角|男主角|女一号|男一号|女主|男主)",
                                    "")
                            .trim();
            if (!containsCjk(s) || containsHangulOrKana(s)) continue;
            if ("自己".equals(s) || "本人".equals(s)) return "本人";
            if ("演员".equals(s)
                    || "主演".equals(s)
                    || "配角".equals(s)
                    || "客串".equals(s)
                    || "特别出演".equals(s)
                    || "友情出演".equals(s)
                    || "男主角".equals(s)
                    || "女主角".equals(s)
                    || "未知".equals(s)
                    || "暂无".equals(s)) {
                continue;
            }
            if (!s.isEmpty() && s.length() <= 16 && !valid.contains(s)) {
                valid.add(s);
                if (valid.size() >= 2) break;
            }
        }
        if (valid.isEmpty()) {
            return isVoice ? "配音" : "主演";
        }
        String joined = valid.size() == 1 ? valid.get(0) : (valid.get(0) + " / " + valid.get(1));
        return isVoice ? ("配音 " + joined) : ("饰 " + joined);
    }

    static String formatWorkCardSubtitle(int category, String rawRole) {
        if (category == WORK_CAT_VARIETY) {
            return "综艺 · 本人";
        }
        String catName = category == WORK_CAT_SERIES ? "剧集" : "电影";
        String r = rawRole == null ? "" : rawRole.trim();
        for (String pfx : new String[] {"电影 · ", "剧集 · ", "综艺 · ", "电影·", "剧集·", "综艺·"}) {
            if (r.startsWith(pfx)) {
                r = r.substring(pfx.length()).trim();
                break;
            }
        }
        String clean =
                ("导演".equals(r) || "编剧".equals(r) || "制片人".equals(r))
                        ? r
                        : sanitizeChineseWorkRole(r, false);
        return catName + " · " + clean;
    }

    static String inferConstellation(String birthday) {
        if (birthday == null || birthday.trim().isEmpty()) return "";
        String[] parts = birthday.trim().split("\\D+");
        List<Integer> nums = new ArrayList<>(3);
        for (String p : parts) {
            if (!p.isEmpty()) {
                try {
                    nums.add(Integer.parseInt(p));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        int month;
        int day;
        if (nums.size() >= 3 && nums.get(0) >= 1850) {
            month = nums.get(1);
            day = nums.get(2);
        } else if (nums.size() == 2) {
            month = nums.get(0);
            day = nums.get(1);
        } else {
            return "";
        }
        if (month < 1 || month > 12 || day < 1 || day > 31) return "";
        int md = month * 100 + day;
        if (md >= 120 && md <= 218) return "水瓶座";
        if (md >= 219 && md <= 320) return "双鱼座";
        if (md >= 321 && md <= 419) return "白羊座";
        if (md >= 420 && md <= 520) return "金牛座";
        if (md >= 521 && md <= 621) return "双子座";
        if (md >= 622 && md <= 722) return "巨蟹座";
        if (md >= 723 && md <= 822) return "狮子座";
        if (md >= 823 && md <= 922) return "处女座";
        if (md >= 923 && md <= 1023) return "天秤座";
        if (md >= 1024 && md <= 1122) return "天蝎座";
        if (md >= 1123 && md <= 1221) return "射手座";
        return "摩羯座";
    }

    static String chineseNameToStandardPinyin(String chineseName, String hintForeign) {
        if (chineseName == null) return "";
        String clean = chineseName.trim();
        if (!isPureChineseName(clean) || clean.length() < 2) {
            return hintForeign == null ? "" : hintForeign.trim();
        }
        int surnameLen = 1;
        String surname = null;
        if (clean.length() >= 3) {
            String p2 = clean.substring(0, 2);
            if (COMPOUND_SURNAMES.containsKey(p2)) {
                surnameLen = 2;
                surname = COMPOUND_SURNAMES.get(p2);
            }
        }
        if (surname == null) {
            Character c0 = clean.charAt(0);
            if (POLYPHONIC_SURNAMES.containsKey(c0)) {
                surname = POLYPHONIC_SURNAMES.get(c0);
            } else {
                surname = capitalizeWord(transliterateHanToAscii(String.valueOf(c0)));
            }
        }
        String givenRaw = clean.substring(surnameLen);
        StringBuilder givenSb = new StringBuilder();
        for (int i = 0; i < givenRaw.length(); i++) {
            String py = transliterateHanToAscii(String.valueOf(givenRaw.charAt(i)));
            if (!py.isEmpty()) givenSb.append(py.toLowerCase(Locale.ROOT));
        }
        String given = capitalizeWord(givenSb.toString());
        if (!surname.isEmpty() && !given.isEmpty()) {
            return surname + " " + given;
        }
        // Fallback when ICU Transliterator is unavailable on Pure-JVM host tests: flip inverted
        // 2-word hint
        if (hintForeign != null && !hintForeign.trim().isEmpty()) {
            String firstSeg = hintForeign.split("[/,，;；\\(（]")[0].trim();
            String[] words = firstSeg.split("\\s+");
            if (words.length == 2
                    && words[0].matches("[A-Za-z]+")
                    && words[1].matches("[A-Za-z]+")) {
                if (surname.isEmpty() || words[1].equalsIgnoreCase(surname)) {
                    return capitalizeWord(words[1]) + " " + capitalizeWord(words[0]);
                }
                return capitalizeWord(words[0]) + " " + capitalizeWord(words[1]);
            }
            return firstSeg;
        }
        return "";
    }

    private static String transliterateHanToAscii(String han) {
        if (han == null || han.isEmpty()) return "";
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Class<?> cls = Class.forName("android.icu.text.Transliterator");
                Method getInst = cls.getMethod("getInstance", String.class);
                Object trans = getInst.invoke(null, "Han-Latin; Latin-ASCII");
                Method tr = cls.getMethod("transliterate", String.class);
                Object res = tr.invoke(trans, han);
                if (res != null) {
                    return res.toString().replaceAll("[^A-Za-z]", "");
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    static String formatActorSubtitleName(
            String actorName,
            String rawForeignName,
            String nationality,
            String birthplace,
            String biography) {
        String cleanName = actorName == null ? "" : actorName.trim();
        String rawF = rawForeignName == null ? "" : rawForeignName.trim();
        String origin =
                (nationality == null ? "" : nationality)
                        + " "
                        + (birthplace == null ? "" : birthplace);
        String bioHead =
                biography == null
                        ? ""
                        : (biography.length() > 64 ? biography.substring(0, 64) : biography);

        boolean nonMainland = false;
        for (String kw : NON_MAINLAND_KEYWORDS) {
            if (origin.contains(kw)
                    || bioHead.contains(kw + "女")
                    || bioHead.contains(kw + "男")
                    || bioHead.contains(kw + "演员")
                    || bioHead.contains("中国" + kw)) {
                nonMainland = true;
                break;
            }
        }
        boolean mainland = false;
        if (!nonMainland && isPureChineseName(cleanName) && cleanName.length() <= 5) {
            for (String kw : MAINLAND_KEYWORDS) {
                if (origin.contains(kw) || bioHead.contains(kw)) {
                    mainland = true;
                    break;
                }
            }
            if (!mainland && origin.trim().isEmpty() && !containsHangulOrKana(rawF)) {
                mainland = true;
            }
        }
        if (mainland) {
            String py = chineseNameToStandardPinyin(cleanName, rawF);
            if (!py.isEmpty()) return py;
        }
        if (!rawF.isEmpty()) {
            String cleaned = PAREN_ROLE_RE.matcher(rawF.split("[/,，;；]")[0]).replaceAll("").trim();
            if (!cleaned.equals(cleanName)) return cleaned;
        }
        return "";
    }

    static List<ActorWorkItem> sortWorks(List<ActorWorkItem> works, int sortMode) {
        if (works == null || works.isEmpty()) return Collections.emptyList();
        List<ActorWorkItem> copy = new ArrayList<>(works);
        Collections.sort(
                copy,
                new Comparator<ActorWorkItem>() {
                    @Override
                    public int compare(ActorWorkItem a, ActorWorkItem b) {
                        int ya = parseWorkYear(a.year, a.releaseDate);
                        int yb = parseWorkYear(b.year, b.releaseDate);
                        if (sortMode == SORT_TIME) {
                            if (ya != yb) return Integer.compare(yb, ya);
                            int cmpDate = b.releaseDate.compareTo(a.releaseDate);
                            if (cmpDate != 0) return cmpDate;
                            return Double.compare(b.popularity, a.popularity);
                        } else if (sortMode == SORT_RATING) {
                            double ra = a.rating > 0 ? a.rating : -1.0;
                            double rb = b.rating > 0 ? b.rating : -1.0;
                            if (Math.abs(ra - rb) > 0.001) return Double.compare(rb, ra);
                            if (Math.abs(a.popularity - b.popularity) > 0.001) {
                                return Double.compare(b.popularity, a.popularity);
                            }
                            return Integer.compare(yb, ya);
                        } else {
                            if (Math.abs(a.popularity - b.popularity) > 0.001) {
                                return Double.compare(b.popularity, a.popularity);
                            }
                            if (Math.abs(a.rating - b.rating) > 0.001) {
                                return Double.compare(b.rating, a.rating);
                            }
                            return Integer.compare(yb, ya);
                        }
                    }
                });
        return copy;
    }

    static ActorHeroPhoto selectNextHeroPhoto(
            String actorKey, List<ActorHeroPhoto> photos, double viewportAspect) {
        if (photos == null || photos.isEmpty()) return null;
        List<ActorHeroPhoto> deduped = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ActorHeroPhoto p : photos) {
            if (p != null && !p.url.isEmpty() && seen.add(p.url)) {
                deduped.add(p);
            }
        }
        if (deduped.isEmpty()) return null;
        if (deduped.size() == 1) return deduped.get(0);

        List<String> history;
        synchronized (SHOWN_HERO_HISTORY) {
            history = SHOWN_HERO_HISTORY.get(actorKey);
            if (history == null) {
                history = new ArrayList<>();
                SHOWN_HERO_HISTORY.put(actorKey, history);
            }
        }
        String prev = history.isEmpty() ? "" : history.get(history.size() - 1);
        if (history.size() >= deduped.size()) {
            history.clear();
            if (!prev.isEmpty()) history.add(prev);
        }

        double clampedAspect = Math.max(0.50, Math.min(2.6, viewportAspect));
        boolean wantsLandscape = clampedAspect >= 1.12;
        List<ActorHeroPhoto> pool = new ArrayList<>();
        for (ActorHeroPhoto p : deduped) {
            if (wantsLandscape ? p.aspectRatio() >= 1.05 : p.aspectRatio() <= 1.12) {
                pool.add(p);
            }
        }
        if (pool.isEmpty()) pool = deduped;

        List<ActorHeroPhoto> unseen = new ArrayList<>();
        for (ActorHeroPhoto p : pool) {
            if (!history.contains(p.url)) unseen.add(p);
        }
        if (unseen.isEmpty()) {
            for (ActorHeroPhoto p : deduped) {
                if (!p.url.equals(prev)) unseen.add(p);
            }
        }
        List<ActorHeroPhoto> candidates = unseen.isEmpty() ? pool : unseen;
        int window = Math.min(candidates.size(), Math.max(1, Math.min(6, candidates.size())));
        ActorHeroPhoto picked = candidates.get(HERO_RANDOM.nextInt(window));
        synchronized (SHOWN_HERO_HISTORY) {
            if (!history.contains(picked.url)) history.add(picked.url);
        }
        return picked;
    }

    // =========================================================================
    // 2. Async Cast Strip Resolution & Top-Weighted Portrait Loader
    // =========================================================================

    static void fetchCastAsync(
            final MainActivity a,
            final String title,
            final String year,
            final String rawDirector,
            final String rawActors,
            final String knownDoubanId,
            final List<TmdbService.CastCredit> tmdbCredits,
            final CastCallback cb) {
        if (cb == null) return;
        final List<CastMember> seed = buildCombinedSeedCast(rawDirector, rawActors, tmdbCredits);
        if (a == null || a.privateMode) {
            cb.onCastResolved(seed);
            return;
        }
        final String cleanTitle =
                SeasonParser.stripSeriesEditionSuffix(title == null ? "" : title).trim();
        final String cleanYear = year == null ? "" : year.trim();
        final String cleanDbId = knownDoubanId == null ? "" : knownDoubanId.trim();
        if (cleanTitle.isEmpty() && seed.isEmpty() && cleanDbId.isEmpty()) {
            cb.onCastResolved(Collections.<CastMember>emptyList());
            return;
        }
        final int tmdbCount = tmdbCredits == null ? 0 : tmdbCredits.size();
        final String cacheKey =
                "cast:"
                        + cleanDbId
                        + "|"
                        + cleanTitle
                        + "|"
                        + cleanYear
                        + "|"
                        + seed.size()
                        + "|"
                        + tmdbCount;
        List<CastMember> hit = CAST_CACHE.get(cacheKey);
        if (hit != null && hasCompleteOrMajorityAvatars(hit)) {
            cb.onCastResolved(hit);
            return;
        }
        if (!seed.isEmpty()) {
            cb.onCastResolved(seed);
        }

        final int ticket = a.generation;
        CAST_POOL.execute(
                () -> {
                    if (a.isTerminating() || a.privateMode || ticket != a.generation) return;
                    List<CastMember> resolved =
                            resolveCastBlocking(
                                    a, cleanTitle, cleanYear, cleanDbId, seed, tmdbCredits);
                    if (!resolved.isEmpty()) {
                        if (hasAnyAvatar(resolved)) {
                            CAST_CACHE.put(cacheKey, resolved);
                        }
                        final List<CastMember> snap = Collections.unmodifiableList(resolved);
                        a.ui.post(
                                () -> {
                                    if (!a.isTerminating() && ticket == a.generation) {
                                        cb.onCastResolved(snap);
                                    }
                                });
                    }
                });
    }

    private static List<CastMember> resolveCastBlocking(
            MainActivity a,
            String cleanTitle,
            String cleanYear,
            String knownDoubanId,
            List<CastMember> seed,
            List<TmdbService.CastCredit> tmdbCredits) {
        String dbId = knownDoubanId;
        if (dbId.isEmpty() && !cleanTitle.isEmpty()) {
            dbId = lookupDoubanSubjectId(cleanTitle, cleanYear);
        }
        List<CastMember> doubanCast = Collections.emptyList();
        if (!dbId.isEmpty()) {
            String tvBody =
                    fetchHttpText(
                            "https://m.douban.com/rexxar/api/v2/tv/" + dbId + "/credits",
                            "https://m.douban.com/movie/subject/" + dbId + "/",
                            true);
            doubanCast = parseDoubanCreditsJson(tvBody);
            if (doubanCast.isEmpty()) {
                String mvBody =
                        fetchHttpText(
                                "https://m.douban.com/rexxar/api/v2/movie/" + dbId + "/credits",
                                "https://m.douban.com/movie/subject/" + dbId + "/",
                                true);
                doubanCast = parseDoubanCreditsJson(mvBody);
            }
        }

        List<CastMember> merged = new ArrayList<>();
        Map<String, Integer> byKey = new HashMap<>();
        for (CastMember dm : doubanCast) {
            String key = canonicalActorKey(dm.name);
            if (dm.name.isEmpty() || key.isEmpty()) continue;
            Integer existingIdx = byKey.get(key);
            if (existingIdx != null) {
                CastMember prev = merged.get(existingIdx);
                merged.set(
                        existingIdx,
                        prev.withResolved(
                                mergeCastRoles(prev.role, dm.role),
                                !prev.avatarUrl.isEmpty() ? prev.avatarUrl : dm.avatarUrl,
                                !prev.doubanCelebrityId.isEmpty()
                                        ? prev.doubanCelebrityId
                                        : dm.doubanCelebrityId,
                                prev.tmdbPersonId));
                continue;
            }
            byKey.put(key, merged.size());
            merged.add(dm);
            if (!dm.avatarUrl.isEmpty() || !dm.doubanCelebrityId.isEmpty()) {
                ACTOR_PORTRAIT_CACHE.put(key, dm);
                ACTOR_PORTRAIT_CACHE.put(dm.name, dm);
            }
        }
        for (CastMember sm : seed) {
            String key = canonicalActorKey(sm.name);
            if (sm.name.isEmpty() || key.isEmpty()) continue;
            Integer idx = byKey.get(key);
            if (idx != null) {
                CastMember cur = merged.get(idx);
                merged.set(
                        idx,
                        cur.withResolved(
                                mergeCastRoles(cur.role, sm.role),
                                !cur.avatarUrl.isEmpty() ? cur.avatarUrl : sm.avatarUrl,
                                !cur.doubanCelebrityId.isEmpty()
                                        ? cur.doubanCelebrityId
                                        : sm.doubanCelebrityId,
                                cur.tmdbPersonId > 0 ? cur.tmdbPersonId : sm.tmdbPersonId));
            } else if (merged.size() < 20) {
                byKey.put(key, merged.size());
                merged.add(sm);
            }
        }
        if (tmdbCredits != null) {
            for (TmdbService.CastCredit tc : tmdbCredits) {
                if (tc == null || tc.name.isEmpty()) continue;
                String cleanTcName = normalizeActorDisplayName(tc.name, null);
                String key = canonicalActorKey(cleanTcName);
                if (key.isEmpty()) continue;
                String normUrl = normalizePortraitUrl(tc.profileUrl);
                String cleanRole =
                        "导演".equals(tc.role) ? "导演" : sanitizeChineseWorkRole(tc.role, false);
                Integer idx = byKey.get(key);
                if (idx != null) {
                    CastMember cur = merged.get(idx);
                    merged.set(
                            idx,
                            cur.withResolved(
                                    mergeCastRoles(cur.role, cleanRole),
                                    !cur.avatarUrl.isEmpty() ? cur.avatarUrl : normUrl,
                                    cur.doubanCelebrityId,
                                    cur.tmdbPersonId > 0 ? cur.tmdbPersonId : tc.personId));
                } else if (merged.size() < 20) {
                    byKey.put(key, merged.size());
                    merged.add(
                            new CastMember(
                                    cleanTcName.isEmpty() ? tc.name : cleanTcName,
                                    cleanRole,
                                    normUrl,
                                    "",
                                    tc.personId));
                }
            }
        }

        // Fill missing portraits across ALL displayed cast members in parallel (removing the old
        // 8-actor cliff that turned cast members 8+ into surname-only ovals).
        int lookupBudget = Math.min(20, merged.size());
        Map<Integer, java.util.concurrent.Future<CastMember>> pendingLookups =
                new LinkedHashMap<>();
        for (int i = 0; i < lookupBudget; i++) {
            final CastMember m = merged.get(i);
            if (!m.avatarUrl.isEmpty()) continue;
            final String key = canonicalActorKey(m.name);
            CastMember cached = ACTOR_PORTRAIT_CACHE.get(key);
            if (cached == null) cached = ACTOR_PORTRAIT_CACHE.get(m.name);
            if (cached != null && !cached.avatarUrl.isEmpty()) {
                merged.set(
                        i,
                        m.withResolved(
                                m.role,
                                cached.avatarUrl,
                                !m.doubanCelebrityId.isEmpty()
                                        ? m.doubanCelebrityId
                                        : cached.doubanCelebrityId,
                                m.tmdbPersonId > 0 ? m.tmdbPersonId : cached.tmdbPersonId));
                continue;
            }
            try {
                pendingLookups.put(
                        i,
                        ACTOR_PROFILE_POOL.submit(() -> resolveSingleActorPortrait(a, m)));
            } catch (Throwable ignored) {
                CastMember syncFound = resolveSingleActorPortrait(a, m);
                if (syncFound != null
                        && (!syncFound.avatarUrl.isEmpty()
                                || !syncFound.doubanCelebrityId.isEmpty())) {
                    ACTOR_PORTRAIT_CACHE.put(key, syncFound);
                    ACTOR_PORTRAIT_CACHE.put(m.name, syncFound);
                    merged.set(i, syncFound);
                }
            }
        }
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5500L);
        for (Map.Entry<Integer, java.util.concurrent.Future<CastMember>> e :
                pendingLookups.entrySet()) {
            int idx = e.getKey();
            CastMember orig = merged.get(idx);
            long remNs = Math.max(50_000_000L, deadlineNs - System.nanoTime());
            try {
                CastMember found = e.getValue().get(remNs, TimeUnit.NANOSECONDS);
                if (found != null
                        && (!found.avatarUrl.isEmpty() || !found.doubanCelebrityId.isEmpty())) {
                    String key = canonicalActorKey(orig.name);
                    ACTOR_PORTRAIT_CACHE.put(key, found);
                    ACTOR_PORTRAIT_CACHE.put(orig.name, found);
                    merged.set(idx, found);
                }
            } catch (Throwable ignored) {
                e.getValue().cancel(false);
            }
        }
        return merged;
    }

    private static boolean hasCompleteOrMajorityAvatars(List<CastMember> list) {
        if (list == null || list.isEmpty()) return false;
        int withAvatar = 0;
        for (CastMember m : list) {
            if (m != null && !m.avatarUrl.isEmpty()) withAvatar++;
        }
        return withAvatar > 0 && (withAvatar == list.size() || withAvatar * 4 >= list.size() * 3);
    }

    private static CastMember resolveSingleActorPortrait(MainActivity a, CastMember seed) {
        String name = seed.name;
        if (name.isEmpty()) return seed;

        // 1. Douban celebrity suggest
        try {
            String enc = URLEncoder.encode(name, "UTF-8");
            String body =
                    fetchHttpText(
                            "https://movie.douban.com/j/subject_suggest?q=" + enc,
                            "https://movie.douban.com/",
                            false);
            if (body != null && body.trim().startsWith("[")) {
                JSONArray arr = new JSONArray(body);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it == null) continue;
                    if (!"celebrity".equalsIgnoreCase(it.optString("type", ""))) continue;
                    String title = it.optString("title", "").trim();
                    if (name.equals(title)
                            || title.startsWith(name + "·")
                            || title.startsWith(name + " ")) {
                        String cid = it.optString("id", "").trim();
                        String img = upgradeToHdPhotoUrl(it.optString("img", ""), false);
                        if (!img.isEmpty()) {
                            return seed.withResolved(seed.role, img, cid, seed.tmdbPersonId);
                        }
                        if (!cid.isEmpty()) {
                            String cInfo =
                                    fetchHttpText(
                                            "https://m.douban.com/rexxar/api/v2/celebrity/" + cid,
                                            "https://m.douban.com/movie/celebrity/" + cid + "/",
                                            true);
                            if (cInfo != null && cInfo.trim().startsWith("{")) {
                                String av = extractDoubanCelebAvatar(new JSONObject(cInfo), false);
                                if (!av.isEmpty()) {
                                    return seed.withResolved(seed.role, av, cid, seed.tmdbPersonId);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 2. Entertainment-verified Baidu Baike OpenAPI
        try {
            String enc = URLEncoder.encode(name, "UTF-8");
            String bkBody =
                    fetchHttpText(
                            "https://baike.baidu.com/api/openapi/BaikeLemmaCardApi?scope=103&format=json&appid=379020&bk_key="
                                    + enc,
                            "https://baike.baidu.com/",
                            false);
            if (bkBody != null && bkBody.trim().startsWith("{")) {
                JSONObject bkObj = new JSONObject(bkBody);
                if (isVerifiedEntertainmentBaikePayload(bkObj, name)) {
                    String img = upgradeToHdPhotoUrl(bkObj.optString("image", ""), false);
                    if (!img.isEmpty()) {
                        return seed.withResolved(
                                seed.role, img, seed.doubanCelebrityId, seed.tmdbPersonId);
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 3. TMDB person search fallback (when configured)
        if (a != null && TmdbService.isAllowedForArtwork(a)) {
            try {
                String enc = URLEncoder.encode(name, "UTF-8");
                JSONObject res =
                        TmdbService.studioJson(
                                a,
                                "/search/person?language=zh-CN&include_adult=false&query=" + enc);
                JSONArray results = res == null ? null : res.optJSONArray("results");
                if (results != null && results.length() > 0) {
                    JSONObject p0 = results.optJSONObject(0);
                    if (p0 != null) {
                        int pid = p0.optInt("id", 0);
                        String pPath = p0.optString("profile_path", "").trim();
                        if (!pPath.isEmpty()) {
                            String url = TmdbService.imageUrl(a, pPath, "w500");
                            return seed.withResolved(seed.role, url, seed.doubanCelebrityId, pid);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return seed;
    }

    /**
     * Loads a crisp top-weighted face-preserving portrait into {@code target} (with automatic
     * Douban/Baike Referer headers, {@code /raw/ -> /l/ -> /m/} fallback, and {@code a.images} LRU
     * caching).
     */
    static void loadPortraitBitmap(
            final MainActivity a,
            final String rawUrl,
            final ImageView target,
            final int targetWidthPx,
            final int targetHeightPx,
            final boolean topWeightedCrop,
            final BitmapReadyCallback onReady) {
        if (a == null || a.privateMode || rawUrl == null || rawUrl.trim().isEmpty()) return;
        final String cleanUrl = rawUrl.trim();
        final int wPx = Math.max(64, targetWidthPx);
        final int hPx = Math.max(64, targetHeightPx);
        final String cacheKey =
                "actor-img|"
                        + cleanUrl
                        + "|"
                        + wPx
                        + "x"
                        + hPx
                        + "|"
                        + (topWeightedCrop ? "tw" : "raw");
        if (target != null) {
            target.setTag(cacheKey);
        }
        Bitmap cached = a.images != null ? a.images.get(cacheKey) : null;
        if (cached != null && !cached.isRecycled()) {
            if (target != null) {
                target.animate().cancel();
                target.setAlpha(1f);
                target.setImageBitmap(cached);
            }
            if (onReady != null) onReady.onBitmapReady(cached);
            return;
        }

        PORTRAIT_IMG_POOL.execute(
                () -> {
                    if (a.isTerminating() || a.privateMode) return;
                    byte[] bytes =
                            downloadPortraitBytesWithFallback(cleanUrl, wPx >= 500 || hPx >= 500);
                    if (bytes == null || bytes.length < 64) return;
                    Bitmap decoded = decodeScaledBitmap(bytes, wPx, hPx);
                    if (decoded == null || decoded.isRecycled()) return;
                    final Bitmap finalBmp =
                            topWeightedCrop ? cropTopWeightedBitmap(decoded, wPx, hPx) : decoded;
                    if (a.images != null && finalBmp != null && !finalBmp.isRecycled()) {
                        a.images.put(cacheKey, finalBmp);
                    }
                    a.ui.post(
                            () -> {
                                if (a.isTerminating()) return;
                                if (target != null && cacheKey.equals(target.getTag())) {
                                    boolean wasEmpty = target.getDrawable() == null;
                                    target.setImageBitmap(finalBmp);
                                    if (wasEmpty && !MobileMotion.isReduced(a)) {
                                        target.animate().cancel();
                                        target.setAlpha(0f);
                                        target.animate()
                                                .alpha(1f)
                                                .setDuration(180L)
                                                .setInterpolator(
                                                        MotionTokens.createDecelerateInterpolator())
                                                .start();
                                    } else {
                                        target.setAlpha(1f);
                                    }
                                }
                                if (onReady != null) onReady.onBitmapReady(finalBmp);
                            });
                });
    }

    private static Bitmap cropTopWeightedBitmap(Bitmap src, int outW, int outH) {
        if (src == null || src.isRecycled() || outW <= 0 || outH <= 0) return src;
        int sw = Math.max(1, src.getWidth());
        int sh = Math.max(1, src.getHeight());
        float scale = Math.max((float) outW / sw, (float) outH / sh);
        float drawW = sw * scale;
        float drawH = sh * scale;
        float dx = (outW - drawW) * 0.5f;
        float extraH = Math.max(0f, drawH - outH);
        // 12% top headroom bias keeps the actor's face and eyes centered in vertical stadiums &
        // circles
        float dy = -(extraH * 0.12f);
        try {
            Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Paint pt = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(src, null, new RectF(dx, dy, dx + drawW, dy + drawH), pt);
            return out;
        } catch (OutOfMemoryError oom) {
            return src;
        }
    }

    private static Bitmap decodeScaledBitmap(byte[] bytes, int reqW, int reqH) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while ((bounds.outWidth / (sample * 2)) >= reqW
                    && (bounds.outHeight / (sample * 2)) >= reqH) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] downloadPortraitBytesWithFallback(String rawUrl, boolean largeHero) {
        int maxBytes = (largeHero ? 12 : 5) * 1024 * 1024;
        String lower = rawUrl.toLowerCase(Locale.ROOT);
        if (lower.contains("image.tmdb.org/")) {
            byte[] doh =
                    TmdbService.fetchImageBytesWithDoh(
                            rawUrl, Collections.<String, String>emptyMap(), maxBytes);
            if (doh != null && doh.length > 128) return doh;
        }
        List<String> candidates = new ArrayList<>(5);
        candidates.add(rawUrl);
        if (lower.contains("doubanio.com")) {
            if (rawUrl.contains("/raw/public/")) {
                candidates.add(rawUrl.replace("/raw/public/", "/l/public/"));
                candidates.add(rawUrl.replace("/raw/public/", "/m/public/"));
            } else if (rawUrl.contains("/l/public/")) {
                if (largeHero) {
                    candidates.add(0, rawUrl.replace("/l/public/", "/raw/public/"));
                }
                candidates.add(rawUrl.replace("/l/public/", "/m/public/"));
            }
            String primary = candidates.get(0);
            if (primary.contains("://img3.doubanio.com/")) {
                candidates.add(primary.replace("://img3.doubanio.com/", "://img1.doubanio.com/"));
            }
            if (rawUrl.endsWith(".jpg")) {
                candidates.add(rawUrl.substring(0, rawUrl.length() - 4) + ".webp");
            }
        }
        Set<String> tried = new HashSet<>();
        for (String urlStr : candidates) {
            if (urlStr == null || urlStr.isEmpty() || !tried.add(urlStr)) continue;
            byte[] data = fetchRawImageBytes(urlStr, maxBytes);
            if (data != null && looksLikeImage(data)) return data;
        }
        return null;
    }

    private static byte[] fetchRawImageBytes(String urlStr, int maxBytes) {
        HttpURLConnection conn = null;
        try {
            String cur = urlStr;
            for (int hop = 0; hop < 4; hop++) {
                if (conn != null) conn.disconnect();
                conn = ProxyAddress.openHttpConnection(new URL(cur));
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(4500);
                conn.setReadTimeout(6500);
                conn.setRequestProperty("User-Agent", DESKTOP_UA);
                conn.setRequestProperty(
                        "Accept", "image/webp,image/jpeg,image/png,image/*,*/*;q=0.8");
                ImageLoader.applyArtworkHeaders(conn, cur, null);
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400 && code != 304) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) return null;
                    cur = new URL(new URL(cur), loc.trim()).toString();
                    continue;
                }
                if (code < 200 || code >= 300) return null;
                break;
            }
            if (conn == null) return null;
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (bos.size() + n > maxBytes) return null;
                    bos.write(buf, 0, n);
                }
                return bos.toByteArray();
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean looksLikeImage(byte[] b) {
        if (b == null || b.length < 16) return false;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return true;
        if ((b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47) return true;
        if (b[0] == 'R'
                && b[1] == 'I'
                && b[2] == 'F'
                && b[3] == 'F'
                && b[8] == 'W'
                && b[9] == 'E'
                && b[10] == 'B'
                && b[11] == 'P') return true;
        return b[0] == 'G' && b[1] == 'I' && b[2] == 'F';
    }

    // =========================================================================
    // 3. Full iOS-Parity Actor Profile Aggregator (Douban + Baike + 360 + TMDB)
    // =========================================================================

    static void fetchActorProfileAsync(
            final MainActivity a, final CastMember seed, final ProfileCallback cb) {
        if (cb == null) return;
        fetchActorProfileProgressiveAsync(
                a,
                seed,
                (detail, isFinal) -> {
                    if (isFinal) cb.onProfileResolved(detail);
                });
    }

    /**
     * Fast, progressive multi-wave actor profile loader:
     * <ol>
     *   <li>0ms RAM cache hit or &lt;10ms local disk cache hit (skipped in {@code privateMode}).
     *   <li>Dedicated {@link #ACTOR_PROFILE_POOL} (never blocked by cast-avatar background fetches).
     *   <li>Launches Douban, Baidu Baike, 360 Baike, and TMDB truly in parallel (TMDB never blocks
     *       Douban on non-VPN networks) and streams incremental merged snapshots to the UI as soon
     *       as the fastest source (typically Douban Wave 1 in ~350-600ms) lands.
     * </ol>
     */
    static void fetchActorProfileProgressiveAsync(
            final MainActivity a, final CastMember seed, final ProgressiveProfileCallback cb) {
        if (cb == null || seed == null) return;
        if (a == null || a.privateMode) {
            cb.onProfileUpdate(
                    new ActorProfileDetail(
                            seed.name,
                            "",
                            seed.role.isEmpty() ? "演员" : seed.role,
                            "",
                            "",
                            "",
                            "",
                            "",
                            "",
                            "",
                            "",
                            "",
                            "",
                            "",
                            Collections.<ActorHeroPhoto>emptyList(),
                            Collections.<ActorWorkItem>emptyList()),
                    true);
            return;
        }

        final String cacheKey =
                "profile:" + seed.name + "|" + seed.doubanCelebrityId + "|" + seed.tmdbPersonId;
        ActorProfileDetail hit = PROFILE_CACHE.get(cacheKey);
        if (hit != null && (!hit.works.isEmpty() || !hit.biography.isEmpty())) {
            cb.onProfileUpdate(hit, true);
            return;
        }

        final int ticket = a.generation;
        ACTOR_PROFILE_POOL.execute(
                () -> {
                    if (a.isTerminating() || a.privateMode) return;
                    // Fast local disk cache hit (< 10ms)
                    ActorProfileDetail diskHit = readProfileDiskCache(a, cacheKey);
                    if (diskHit != null
                            && (!diskHit.works.isEmpty() || !diskHit.biography.isEmpty())) {
                        PROFILE_CACHE.put(cacheKey, diskHit);
                        a.ui.post(
                                () -> {
                                    if (!a.isTerminating() && ticket == a.generation) {
                                        cb.onProfileUpdate(diskHit, true);
                                    }
                                });
                        return;
                    }

                    final PartialBundle[] doubanSlot = {null};
                    final PartialBundle[] baikeSlot = {null};
                    final PartialBundle[] soBaikeSlot = {null};
                    final PartialBundle[] tmdbSlot = {null};
                    final Object mergeLock = new Object();
                    final boolean[] finalized = {false};
                    final java.util.concurrent.CountDownLatch allDone =
                            new java.util.concurrent.CountDownLatch(4);

                    final Runnable emitIncremental =
                            () -> {
                                final ActorProfileDetail snap;
                                synchronized (mergeLock) {
                                    if (finalized[0]) return;
                                    snap =
                                            mergeActorBundles(
                                                    seed,
                                                    doubanSlot[0],
                                                    baikeSlot[0],
                                                    soBaikeSlot[0],
                                                    tmdbSlot[0]);
                                }
                                if (snap.works.isEmpty()
                                        && snap.biography.isEmpty()
                                        && snap.heroPhotos.isEmpty()) {
                                    return;
                                }
                                a.ui.post(
                                        () -> {
                                            if (!a.isTerminating() && ticket == a.generation) {
                                                cb.onProfileUpdate(snap, false);
                                            }
                                        });
                            };

                    Thread tDouban =
                            new Thread(
                                    () -> {
                                        try {
                                            PartialBundle full =
                                                    fetchDoubanCelebrityBundleProgressive(
                                                            seed.name,
                                                            seed.doubanCelebrityId,
                                                            early -> {
                                                                synchronized (mergeLock) {
                                                                    doubanSlot[0] = early;
                                                                }
                                                                emitIncremental.run();
                                                            });
                                            synchronized (mergeLock) {
                                                doubanSlot[0] = full;
                                            }
                                            emitIncremental.run();
                                        } finally {
                                            allDone.countDown();
                                        }
                                    },
                                    "actor-douban");
                    Thread tBaike =
                            new Thread(
                                    () -> {
                                        try {
                                            PartialBundle b = fetchBaiduBaikeBundle(seed.name);
                                            if (b != null) {
                                                synchronized (mergeLock) {
                                                    baikeSlot[0] = b;
                                                }
                                                emitIncremental.run();
                                            }
                                        } finally {
                                            allDone.countDown();
                                        }
                                    },
                                    "actor-baike");
                    Thread tSo =
                            new Thread(
                                    () -> {
                                        try {
                                            PartialBundle b = fetchSoBaikeBundle(seed.name);
                                            if (b != null) {
                                                synchronized (mergeLock) {
                                                    soBaikeSlot[0] = b;
                                                }
                                                emitIncremental.run();
                                            }
                                        } finally {
                                            allDone.countDown();
                                        }
                                    },
                                    "actor-sobaike");
                    Thread tTmdb =
                            new Thread(
                                    () -> {
                                        try {
                                            if (TmdbService.isAllowedForArtwork(a)
                                                    && !TmdbService.isDirectTransportCoolingDown(
                                                            a)) {
                                                PartialBundle b =
                                                        fetchTmdbPersonBundle(
                                                                a, seed.name, seed.tmdbPersonId);
                                                if (b != null) {
                                                    synchronized (mergeLock) {
                                                        tmdbSlot[0] = b;
                                                    }
                                                    emitIncremental.run();
                                                }
                                            }
                                        } finally {
                                            allDone.countDown();
                                        }
                                    },
                                    "actor-tmdb");
                    tDouban.setDaemon(true);
                    tBaike.setDaemon(true);
                    tSo.setDaemon(true);
                    tTmdb.setDaemon(true);
                    tDouban.start();
                    tBaike.start();
                    tSo.start();
                    tTmdb.start();

                    try {
                        allDone.await(PROFILE_HARD_BUDGET_MS, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }

                    final ActorProfileDetail resolved;
                    synchronized (mergeLock) {
                        finalized[0] = true;
                        resolved =
                                mergeActorBundles(
                                        seed,
                                        doubanSlot[0],
                                        baikeSlot[0],
                                        soBaikeSlot[0],
                                        tmdbSlot[0]);
                    }
                    if (!resolved.works.isEmpty() || !resolved.biography.isEmpty()) {
                        PROFILE_CACHE.put(cacheKey, resolved);
                        writeProfileDiskCache(a, cacheKey, resolved);
                    }
                    a.ui.post(
                            () -> {
                                if (!a.isTerminating() && ticket == a.generation) {
                                    cb.onProfileUpdate(resolved, true);
                                }
                            });
                });
    }

    private static final class PartialBundle {
        String foreignName = "";
        String nationality = "";
        String profession = "";
        String birthday = "";
        String birthplace = "";
        String almaMater = "";
        String height = "";
        String weight = "";
        String measurements = "";
        String bloodType = "";
        String constellation = "";
        String mbti = "";
        String biography = "";
        String avatarUrl = "";
        final List<ActorHeroPhoto> heroPhotos = new ArrayList<>();
        final List<ActorWorkItem> works = new ArrayList<>();
        final Map<String, String> roleOverrides = new HashMap<>();
    }

    private interface EarlyBundleSink {
        void accept(PartialBundle partial);
    }

    private static PartialBundle fetchDoubanCelebrityBundle(String actorName, String knownCelebId) {
        return fetchDoubanCelebrityBundleProgressive(actorName, knownCelebId, null);
    }

    private static PartialBundle fetchDoubanCelebrityBundleProgressive(
            String actorName, String knownCelebId, EarlyBundleSink onWave1) {
        String cid = knownCelebId == null ? "" : knownCelebId.trim();
        if (cid.isEmpty()) {
            cid = lookupDoubanCelebrityId(actorName);
        }
        if (cid.isEmpty()) return null;

        final String celebId = cid;
        final String referer = "https://m.douban.com/movie/celebrity/" + celebId + "/";
        final String[] payloads = new String[5];
        final java.util.concurrent.CountDownLatch wave1Latch =
                new java.util.concurrent.CountDownLatch(3);

        Thread infoThread =
                new Thread(
                        () -> {
                            try {
                                payloads[0] =
                                        fetchHttpText(
                                                "https://m.douban.com/rexxar/api/v2/celebrity/"
                                                        + celebId,
                                                referer,
                                                true);
                            } finally {
                                wave1Latch.countDown();
                            }
                        },
                        "db-info");
        Thread pThread =
                new Thread(
                        () -> {
                            try {
                                payloads[1] =
                                        fetchHttpText(
                                                "https://m.douban.com/rexxar/api/v2/celebrity/"
                                                        + celebId
                                                        + "/photos?start=0&count=30&sortby=size",
                                                referer,
                                                true);
                            } finally {
                                wave1Latch.countDown();
                            }
                        },
                        "db-photos");
        Thread w1Thread =
                new Thread(
                        () -> {
                            try {
                                payloads[2] =
                                        fetchHttpText(
                                                "https://m.douban.com/rexxar/api/v2/celebrity/"
                                                        + celebId
                                                        + "/works?start=0&count=50&sortby=hot",
                                                referer,
                                                true);
                            } finally {
                                wave1Latch.countDown();
                            }
                        },
                        "db-works1");
        Thread w2Thread =
                new Thread(
                        () ->
                                payloads[3] =
                                        fetchHttpText(
                                                "https://m.douban.com/rexxar/api/v2/celebrity/"
                                                        + celebId
                                                        + "/works?start=50&count=50&sortby=hot",
                                                referer,
                                                true),
                        "db-works2");
        infoThread.setDaemon(true);
        pThread.setDaemon(true);
        w1Thread.setDaemon(true);
        w2Thread.setDaemon(true);
        infoThread.start();
        pThread.start();
        w1Thread.start();
        w2Thread.start();

        try {
            wave1Latch.await(2200L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        // Emit Wave 1 immediately (bio + 30 HD photos + top 50 works) without blocking on page 2!
        PartialBundle wave1 = new PartialBundle();
        ingestDoubanCelebInfoJson(payloads[0], wave1);
        ingestDoubanPhotosJson(payloads[1], wave1);
        ingestDoubanWorksJson(payloads[2], 0, actorName, wave1);
        extractBioWorkRoles(wave1.biography, wave1.roleOverrides);
        if (onWave1 != null
                && (!wave1.works.isEmpty()
                        || !wave1.biography.isEmpty()
                        || !wave1.heroPhotos.isEmpty())) {
            onWave1.accept(wave1);
        }

        // Optional Wave 2 enrichment: elessar extra metrics + works(50..100) with short cap
        if (payloads[0] != null && payloads[0].trim().startsWith("{")) {
            try {
                String pid = new JSONObject(payloads[0]).optString("id", "").trim();
                if (!pid.isEmpty()) {
                    payloads[4] =
                            fetchHttpText(
                                    "https://m.douban.com/rexxar/api/v2/elessar/subject/" + pid,
                                    referer,
                                    true);
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            w2Thread.join(1100L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        PartialBundle out = new PartialBundle();
        ingestDoubanCelebInfoJson(payloads[0], out);
        ingestDoubanCelebInfoJson(payloads[4], out);
        ingestDoubanPhotosJson(payloads[1], out);
        ingestDoubanWorksJson(payloads[2], 0, actorName, out);
        ingestDoubanWorksJson(payloads[3], 50, actorName, out);
        extractBioWorkRoles(out.biography, out.roleOverrides);
        return out;
    }

    private static java.io.File profileDiskCacheFile(MainActivity a, String cacheKey) {
        if (a == null || cacheKey == null) return null;
        java.io.File dir = new java.io.File(a.getCacheDir(), "actor_profile_v2");
        if (!dir.exists()) dir.mkdirs();
        return new java.io.File(dir, Integer.toHexString(cacheKey.hashCode()) + ".json");
    }

    private static ActorProfileDetail readProfileDiskCache(MainActivity a, String cacheKey) {
        if (a == null || a.privateMode) return null;
        java.io.File f = profileDiskCacheFile(a, cacheKey);
        if (f == null || !f.isFile()) return null;
        if (System.currentTimeMillis() - f.lastModified() > PROFILE_DISK_TTL_MS) return null;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            String raw = Cms.read(in, 512 * 1024);
            if (raw == null || raw.isEmpty()) return null;
            JSONObject o = new JSONObject(raw);
            if (!cacheKey.equals(o.optString("_k", ""))) return null;
            List<ActorHeroPhoto> photos = new ArrayList<>();
            JSONArray pa = o.optJSONArray("heroPhotos");
            if (pa != null) {
                for (int i = 0; i < pa.length(); i++) {
                    JSONObject p = pa.optJSONObject(i);
                    if (p == null) continue;
                    photos.add(
                            new ActorHeroPhoto(
                                    p.optString("u", ""),
                                    p.optInt("w", 0),
                                    p.optInt("h", 0),
                                    p.optString("s", "portrait"),
                                    p.optDouble("q", 0.0)));
                }
            }
            List<ActorWorkItem> works = new ArrayList<>();
            JSONArray wa = o.optJSONArray("works");
            if (wa != null) {
                for (int i = 0; i < wa.length(); i++) {
                    JSONObject w = wa.optJSONObject(i);
                    if (w == null) continue;
                    works.add(
                            new ActorWorkItem(
                                    w.optString("id", ""),
                                    w.optString("t", ""),
                                    w.optString("r", ""),
                                    w.optString("p", ""),
                                    w.optString("y", ""),
                                    w.optString("d", ""),
                                    w.optDouble("pop", 0.0),
                                    w.optDouble("rt", 0.0),
                                    w.optInt("c", WORK_CAT_MOVIE)));
                }
            }
            return new ActorProfileDetail(
                    o.optString("actorName", ""),
                    o.optString("foreignSubtitle", ""),
                    o.optString("profession", ""),
                    o.optString("birthday", ""),
                    o.optString("birthplace", ""),
                    o.optString("almaMater", ""),
                    o.optString("height", ""),
                    o.optString("weight", ""),
                    o.optString("measurements", ""),
                    o.optString("bloodType", ""),
                    o.optString("constellation", ""),
                    o.optString("mbti", ""),
                    cleanHtmlText(o.optString("biography", "")),
                    o.optString("avatarUrl", ""),
                    photos,
                    works);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeProfileDiskCache(
            MainActivity a, String cacheKey, ActorProfileDetail d) {
        if (a == null || a.privateMode || d == null) return;
        java.io.File f = profileDiskCacheFile(a, cacheKey);
        if (f == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("_k", cacheKey);
            o.put("actorName", d.actorName);
            o.put("foreignSubtitle", d.foreignSubtitle);
            o.put("profession", d.profession);
            o.put("birthday", d.birthday);
            o.put("birthplace", d.birthplace);
            o.put("almaMater", d.almaMater);
            o.put("height", d.height);
            o.put("weight", d.weight);
            o.put("measurements", d.measurements);
            o.put("bloodType", d.bloodType);
            o.put("constellation", d.constellation);
            o.put("mbti", d.mbti);
            o.put("biography", d.biography);
            o.put("avatarUrl", d.avatarUrl);
            JSONArray pa = new JSONArray();
            for (int i = 0; i < Math.min(32, d.heroPhotos.size()); i++) {
                ActorHeroPhoto ph = d.heroPhotos.get(i);
                JSONObject po = new JSONObject();
                po.put("u", ph.url);
                po.put("w", ph.width);
                po.put("h", ph.height);
                po.put("s", ph.source);
                po.put("q", ph.qualityBonus);
                pa.put(po);
            }
            o.put("heroPhotos", pa);
            JSONArray wa = new JSONArray();
            for (int i = 0; i < Math.min(80, d.works.size()); i++) {
                ActorWorkItem wk = d.works.get(i);
                JSONObject wo = new JSONObject();
                wo.put("id", wk.id);
                wo.put("t", wk.title);
                wo.put("r", wk.roleText);
                wo.put("p", wk.posterUrl);
                wo.put("y", wk.year);
                wo.put("d", wk.releaseDate);
                wo.put("pop", wk.popularity);
                wo.put("rt", wk.rating);
                wo.put("c", wk.category);
                wa.put(wo);
            }
            o.put("works", wa);
            java.io.File tmp = new java.io.File(f.getParentFile(), f.getName() + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void ingestDoubanCelebInfoJson(String json, PartialBundle out) {
        if (json == null || !json.trim().startsWith("{")) return;
        try {
            JSONObject info = new JSONObject(json);
            String latin =
                    firstNonEmpty(
                            info.optString("latin_title", ""),
                            info.optString("latin_name", ""),
                            info.optString("en_name", ""));
            if (out.foreignName.isEmpty() && !latin.isEmpty()) out.foreignName = latin;

            JSONArray profs = info.optJSONArray("professions");
            if (profs != null && out.profession.isEmpty()) {
                String joined = joinJsonValueArray(profs);
                if (!joined.isEmpty()) out.profession = joined;
            }
            if (out.birthday.isEmpty()) out.birthday = info.optString("birthday", "").trim();
            if (out.birthplace.isEmpty()) {
                out.birthplace =
                        firstNonEmpty(
                                info.optString("born_place", ""), info.optString("birthplace", ""));
            }
            if (out.constellation.isEmpty()) {
                out.constellation = info.optString("constellation", "").trim();
            }
            for (String bk : new String[] {"intro", "desc", "summary", "abstract"}) {
                String bio = cleanHtmlText(info.optString(bk, ""));
                if (bio.length() > out.biography.length()) out.biography = bio;
            }

            JSONObject extra = info.optJSONObject("extra");
            if (extra != null) {
                if (out.profession.isEmpty()) {
                    String shortInfo = extra.optString("short_info", "");
                    int slash = shortInfo.indexOf('/');
                    String head = (slash > 0 ? shortInfo.substring(0, slash) : shortInfo).trim();
                    if (!head.isEmpty()) out.profession = head.replace(" ", " / ");
                }
                JSONArray pairs = extra.optJSONArray("info");
                if (pairs != null) {
                    for (int i = 0; i < pairs.length(); i++) {
                        JSONArray pair = pairs.optJSONArray(i);
                        if (pair != null && pair.length() >= 2) {
                            ingestKeyVal(
                                    pair.optString(0, ""),
                                    cleanHtmlText(pair.optString(1, "")),
                                    out);
                        }
                    }
                }
            }

            String smallAv = extractDoubanCelebAvatar(info, false);
            if (out.avatarUrl.isEmpty() && !smallAv.isEmpty()) out.avatarUrl = smallAv;
            String hdAv = extractDoubanCelebAvatar(info, true);
            if (!hdAv.isEmpty()) {
                out.heroPhotos.add(new ActorHeroPhoto(hdAv, 1400, 2000, "douban-official", 0.20));
            }
        } catch (Throwable ignored) {
        }
    }

    private static String extractDoubanCelebAvatar(JSONObject info, boolean forHero) {
        if (info == null) return "";
        String raw = "";
        JSONObject cover = info.optJSONObject("cover");
        if (cover != null && cover.optJSONObject("large") != null) {
            raw = cover.optJSONObject("large").optString("url", "");
        }
        if (raw.isEmpty() && info.optJSONObject("cover_img") != null) {
            raw = info.optJSONObject("cover_img").optString("url", "");
        }
        if (raw.isEmpty() && info.optJSONObject("avatar") != null) {
            JSONObject av = info.optJSONObject("avatar");
            raw = firstNonEmpty(av.optString("large", ""), av.optString("normal", ""));
        }
        if (raw.isEmpty()) raw = info.optString("cover_url", "");
        return upgradeToHdPhotoUrl(raw, forHero);
    }

    private static void ingestDoubanPhotosJson(String json, PartialBundle out) {
        if (json == null || !json.trim().startsWith("{")) return;
        try {
            JSONObject obj = new JSONObject(json);
            JSONArray list = obj.optJSONArray("photos");
            if (list == null) list = obj.optJSONArray("items");
            if (list == null) return;

            List<ActorHeroPhoto> batch = new ArrayList<>();
            for (int i = 0; i < list.length(); i++) {
                JSONObject p = list.optJSONObject(i);
                if (p == null) continue;
                String rawUrl = "";
                int w = 0;
                int h = 0;
                JSONObject img = p.optJSONObject("image");
                if (img != null) {
                    JSONObject tier = img.optJSONObject("raw");
                    if (tier == null || tier.optString("url", "").isEmpty()) {
                        tier = img.optJSONObject("large");
                    }
                    if (tier == null || tier.optString("url", "").isEmpty()) {
                        tier = img.optJSONObject("normal");
                    }
                    if (tier != null) {
                        rawUrl = tier.optString("url", "");
                        w = tier.optInt("width", 0);
                        h = tier.optInt("height", 0);
                    }
                }
                if (rawUrl.isEmpty()) {
                    rawUrl = firstNonEmpty(p.optString("large", ""), p.optString("image", ""));
                }
                if (w > 0 && h > 0) {
                    int maxEdge = Math.max(w, h);
                    double ratio = (double) w / (double) h;
                    if (maxEdge < 680 || ratio < 0.48 || ratio > 2.40) continue;
                }
                String hd = upgradeToHdPhotoUrl(rawUrl, true);
                if (hd.isEmpty()) continue;
                double colls = p.optDouble("collections_count", 0);
                double likes = p.optDouble("likers_count", 0);
                double comms = p.optDouble("comments_count", 0);
                double bonus =
                        Math.min(
                                0.10,
                                ((colls * 2.5 + likes) / Math.max(1.0, comms + 10.0)) * 0.015);
                batch.add(
                        new ActorHeroPhoto(
                                hd,
                                w,
                                h,
                                (w > h && h > 0) ? "douban-still" : "douban-photo",
                                bonus));
                if (batch.size() >= 32) break;
            }
            out.heroPhotos.addAll(batch);
        } catch (Throwable ignored) {
        }
    }

    private static void ingestDoubanWorksJson(
            String json, int rankOffset, String actorName, PartialBundle out) {
        if (json == null || !json.trim().startsWith("{")) return;
        try {
            JSONObject obj = new JSONObject(json);
            JSONArray arr = obj.optJSONArray("works");
            if (arr == null) arr = obj.optJSONArray("items");
            if (arr == null) return;

            for (int i = 0; i < arr.length(); i++) {
                JSONObject entry = arr.optJSONObject(i);
                if (entry == null) continue;
                JSONObject subj = entry.optJSONObject("work");
                if (subj == null) subj = entry.optJSONObject("subject");
                if (subj == null) subj = entry.optJSONObject("target");
                if (subj == null) subj = entry;

                String title = subj.optString("title", "").trim();
                if (title.isEmpty()) continue;
                String sid = subj.optString("id", title).trim();

                String poster = "";
                JSONObject pic = subj.optJSONObject("pic");
                if (pic != null) {
                    poster = firstNonEmpty(pic.optString("large", ""), pic.optString("normal", ""));
                }
                if (poster.isEmpty() && subj.optJSONObject("cover") != null) {
                    JSONObject lg = subj.optJSONObject("cover").optJSONObject("large");
                    if (lg != null) poster = lg.optString("url", "");
                }
                if (poster.isEmpty()) poster = subj.optString("cover_url", "");
                poster = normalizePortraitUrl(poster);

                String year = subj.optString("year", "").trim();
                String releaseDate = subj.optString("release_date", "").trim();
                if (releaseDate.isEmpty()) {
                    JSONArray pubs = subj.optJSONArray("pubdates");
                    if (pubs == null) pubs = subj.optJSONArray("pubdate");
                    if (pubs != null && pubs.length() > 0) {
                        String p0 = pubs.optString(0, "");
                        int pIdx = p0.indexOf('(');
                        releaseDate = (pIdx > 0 ? p0.substring(0, pIdx) : p0).trim();
                    }
                }
                if (year.isEmpty()) {
                    year =
                            extractYear4(
                                    releaseDate.isEmpty()
                                            ? subj.optString("card_subtitle", "")
                                            : releaseDate);
                }
                if (releaseDate.isEmpty()) releaseDate = year;

                double rating = 0;
                double ratingCount = 0;
                JSONObject rObj = subj.optJSONObject("rating");
                if (rObj != null) {
                    rating = rObj.optDouble("value", 0);
                    ratingCount = rObj.optDouble("count", 0);
                }

                String rawRole = joinJsonValueArray(entry.optJSONArray("roles"));
                if (rawRole.isEmpty()) rawRole = joinJsonValueArray(subj.optJSONArray("roles"));
                String cleanRole = sanitizeChineseWorkRole(rawRole, false);

                String subtype =
                        subj.optString("subtype", subj.optString("type", ""))
                                .toLowerCase(Locale.ROOT);
                String cardSub = subj.optString("card_subtitle", "");
                String genresText = joinJsonValueArray(subj.optJSONArray("genres"));
                int category = inferWorkCategory(subtype, cleanRole, genresText + " " + cardSub);
                if (shouldExcludeSpuriousWork(title, category, cleanRole, cardSub)) continue;

                int globalRank = rankOffset + i;
                double pop =
                        Math.max(1.0, 110.0 - globalRank)
                                + Math.log10(Math.max(1.0, ratingCount + 1.0)) * 22.0;
                out.works.add(
                        new ActorWorkItem(
                                "douban-" + sid,
                                title,
                                category == WORK_CAT_VARIETY ? "本人" : cleanRole,
                                poster,
                                year,
                                releaseDate,
                                pop,
                                rating,
                                category));
            }
        } catch (Throwable ignored) {
        }
    }

    private static PartialBundle fetchBaiduBaikeBundle(String actorName) {
        if (actorName == null || actorName.trim().isEmpty()) return null;
        try {
            String enc = URLEncoder.encode(actorName.trim(), "UTF-8");
            String body =
                    fetchHttpText(
                            "https://baike.baidu.com/api/openapi/BaikeLemmaCardApi?scope=103&format=json&appid=379020&bk_key="
                                    + enc,
                            "https://baike.baidu.com/",
                            false);
            if (body == null || !body.trim().startsWith("{")) return null;
            JSONObject obj = new JSONObject(body);
            if (!isVerifiedEntertainmentBaikePayload(obj, actorName.trim())) return null;

            PartialBundle out = new PartialBundle();
            out.biography = cleanHtmlText(obj.optString("abstract", ""));
            extractBioWorkRoles(out.biography, out.roleOverrides);

            String rawImg = obj.optString("image", "").trim();
            out.avatarUrl = normalizePortraitUrl(rawImg);
            String hdImg = upgradeToHdPhotoUrl(rawImg, true);
            if (!hdImg.isEmpty()) {
                int w = Math.max(900, obj.optInt("imageWidth", 900));
                int h = Math.max(1200, obj.optInt("imageHeight", 1200));
                out.heroPhotos.add(new ActorHeroPhoto(hdImg, w, h, "baike-official", 0.22));
            }

            JSONArray cards = obj.optJSONArray("card");
            if (cards != null) {
                for (int i = 0; i < cards.length(); i++) {
                    JSONObject c = cards.optJSONObject(i);
                    if (c == null) continue;
                    String k = cleanHtmlText(c.optString("name", ""));
                    String v = joinJsonValueArray(c.optJSONArray("value"));
                    ingestKeyVal(k, v, out);
                }
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static PartialBundle fetchSoBaikeBundle(String actorName) {
        if (actorName == null || actorName.trim().isEmpty()) return null;
        try {
            String enc = URLEncoder.encode(actorName.trim(), "UTF-8");
            String html =
                    fetchHttpText(
                            "https://baike.so.com/doc/search?word=" + enc,
                            "https://baike.so.com/",
                            false);
            if (html == null || html.isEmpty()) return null;
            Matcher tm = Pattern.compile("<title>([^<]+)</title>").matcher(html);
            if (!tm.find()) return null;
            String pageTitle = cleanHtmlText(tm.group(1));
            if (!pageTitle.startsWith(actorName.trim())) return null;
            if (pageTitle.contains("(")
                    && !pageTitle.contains("演员")
                    && !pageTitle.contains("歌手")
                    && !pageTitle.contains("导演")
                    && !pageTitle.contains("艺人")
                    && !html.contains("影视作品")
                    && !html.contains("代表作品")) {
                return null;
            }
            PartialBundle out = new PartialBundle();
            Matcher pm =
                    Pattern.compile(
                                    "class=\"[^\"]*cardlist-name[^\"]*\"[^>]*>([\\s\\S]{1,40}?)</p>\\s*<p[^>]*class=\"[^\"]*cardlist-value[^\"]*\"[^>]*>([\\s\\S]{1,260}?)</p>")
                            .matcher(html);
            int count = 0;
            while (pm.find() && count < 28) {
                ingestKeyVal(cleanHtmlText(pm.group(1)), cleanHtmlText(pm.group(2)), out);
                count++;
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static PartialBundle fetchTmdbPersonBundle(
            MainActivity a, String actorName, int knownPersonId) {
        try {
            int pid = knownPersonId;
            if (pid <= 0 && actorName != null && !actorName.trim().isEmpty()) {
                String enc = URLEncoder.encode(actorName.trim(), "UTF-8");
                JSONObject search =
                        TmdbService.studioJson(
                                a,
                                "/search/person?language=zh-CN&include_adult=false&query=" + enc);
                JSONArray results = search == null ? null : search.optJSONArray("results");
                if (results != null && results.length() > 0) {
                    JSONObject first = results.optJSONObject(0);
                    if (first != null) pid = first.optInt("id", 0);
                }
            }
            if (pid <= 0) return null;
            JSONObject obj =
                    TmdbService.studioJson(
                            a,
                            "/person/"
                                    + pid
                                    + "?language=zh-CN&append_to_response=images,tagged_images,combined_credits");
            if (obj == null) return null;

            PartialBundle out = new PartialBundle();
            String dept = obj.optString("known_for_department", "").toLowerCase(Locale.ROOT);
            if ("acting".equals(dept)) out.profession = "演员";
            else if ("directing".equals(dept)) out.profession = "导演";
            else if ("writing".equals(dept)) out.profession = "编剧";
            else if ("production".equals(dept)) out.profession = "制片人";

            out.birthday = obj.optString("birthday", "").trim();
            out.birthplace = obj.optString("place_of_birth", "").trim();
            out.biography = obj.optString("biography", "").trim();

            JSONArray akas = obj.optJSONArray("also_known_as");
            if (akas != null) {
                for (int i = 0; i < akas.length(); i++) {
                    String alias = akas.optString(i, "").trim();
                    if (alias.matches(".*[A-Za-z].*")) {
                        out.foreignName = alias;
                        break;
                    }
                }
            }
            String profPath = obj.optString("profile_path", "").trim();
            if (!profPath.isEmpty()) {
                out.avatarUrl = TmdbService.imageUrl(a, profPath, "w500");
            }
            JSONObject images = obj.optJSONObject("images");
            JSONArray profiles = images == null ? null : images.optJSONArray("profiles");
            if (profiles != null) {
                for (int i = 0; i < Math.min(24, profiles.length()); i++) {
                    JSONObject p = profiles.optJSONObject(i);
                    if (p == null) continue;
                    String fp = p.optString("file_path", "").trim();
                    if (fp.isEmpty()) continue;
                    out.heroPhotos.add(
                            new ActorHeroPhoto(
                                    TmdbService.imageUrl(a, fp, "original"),
                                    p.optInt("width", 1000),
                                    p.optInt("height", 1500),
                                    "tmdb-profile",
                                    0.15));
                }
            }
            JSONObject tagged = obj.optJSONObject("tagged_images");
            JSONArray tagRes = tagged == null ? null : tagged.optJSONArray("results");
            if (tagRes != null) {
                for (int i = 0; i < Math.min(16, tagRes.length()); i++) {
                    JSONObject t = tagRes.optJSONObject(i);
                    if (t == null) continue;
                    String fp = t.optString("file_path", "").trim();
                    int w = t.optInt("width", 0);
                    int h = t.optInt("height", 0);
                    if (fp.isEmpty() || (w > 0 && Math.max(w, h) < 850)) continue;
                    out.heroPhotos.add(
                            new ActorHeroPhoto(
                                    TmdbService.imageUrl(a, fp, "original"),
                                    w,
                                    h,
                                    "tmdb-tagged",
                                    0.05));
                }
            }

            JSONObject credits = obj.optJSONObject("combined_credits");
            JSONArray castArr = credits == null ? null : credits.optJSONArray("cast");
            if (castArr != null) {
                Set<String> seen = new HashSet<>();
                for (int i = 0; i < castArr.length(); i++) {
                    JSONObject c = castArr.optJSONObject(i);
                    if (c == null) continue;
                    String wid = c.optString("id", "");
                    String mt = c.optString("media_type", "movie");
                    String title = firstNonEmpty(c.optString("title", ""), c.optString("name", ""));
                    if (wid.isEmpty() || title.isEmpty() || !seen.add(mt + ":" + wid)) continue;
                    String rel =
                            firstNonEmpty(
                                    c.optString("release_date", ""),
                                    c.optString("first_air_date", ""));
                    String yr = extractYear4(rel);
                    String pp = c.optString("poster_path", "").trim();
                    String poster = pp.isEmpty() ? "" : TmdbService.imageUrl(a, pp, "w500");
                    String role = sanitizeChineseWorkRole(c.optString("character", ""), false);
                    int epCount = c.optInt("episode_count", 0);
                    JSONArray gids = c.optJSONArray("genre_ids");
                    boolean isVarietyGenre = hasTmdbVarietyGenre(gids);
                    int cat =
                            isVarietyGenre
                                    ? WORK_CAT_VARIETY
                                    : ("tv".equalsIgnoreCase(mt)
                                            ? WORK_CAT_SERIES
                                            : WORK_CAT_MOVIE);
                    if (cat == WORK_CAT_VARIETY && epCount > 0 && epCount <= 2) continue;
                    if (shouldExcludeSpuriousWork(title, cat, role, "")) continue;
                    if ("tv".equalsIgnoreCase(mt)
                            && (cat == WORK_CAT_VARIETY || "本人".equals(role))
                            && poster.isEmpty()) continue;

                    double pop =
                            c.optDouble("popularity", 0)
                                    + Math.min(80.0, c.optDouble("vote_count", 0) * 0.02);
                    out.works.add(
                            new ActorWorkItem(
                                    "tmdb-" + mt + "-" + wid,
                                    title,
                                    cat == WORK_CAT_VARIETY ? "本人" : role,
                                    poster,
                                    yr,
                                    rel,
                                    pop,
                                    c.optDouble("vote_average", 0),
                                    cat));
                }
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ActorProfileDetail mergeActorBundles(
            CastMember seed,
            PartialBundle douban,
            PartialBundle baike,
            PartialBundle soBaike,
            PartialBundle tmdb) {
        String name = seed.name;
        String rawForeign =
                firstNonEmpty(
                        douban != null ? douban.foreignName : "",
                        soBaike != null ? soBaike.foreignName : "",
                        baike != null ? baike.foreignName : "",
                        tmdb != null ? tmdb.foreignName : "");
        String nationality =
                firstNonEmpty(
                        baike != null ? baike.nationality : "",
                        soBaike != null ? soBaike.nationality : "",
                        douban != null ? douban.nationality : "");
        String profession =
                firstNonEmpty(
                        baike != null ? baike.profession : "",
                        douban != null ? douban.profession : "",
                        soBaike != null ? soBaike.profession : "",
                        tmdb != null ? tmdb.profession : "",
                        seed.role.isEmpty() ? "演员" : ("导演".equals(seed.role) ? "导演" : "演员"));
        String birthday =
                firstNonEmpty(
                        baike != null ? baike.birthday : "",
                        douban != null ? douban.birthday : "",
                        soBaike != null ? soBaike.birthday : "",
                        tmdb != null ? tmdb.birthday : "");
        String birthplace =
                firstNonEmpty(
                        douban != null ? douban.birthplace : "",
                        baike != null ? baike.birthplace : "",
                        soBaike != null ? soBaike.birthplace : "",
                        tmdb != null ? tmdb.birthplace : "");
        String height =
                firstNonEmpty(
                        baike != null ? baike.height : "",
                        soBaike != null ? soBaike.height : "",
                        douban != null ? douban.height : "");
        String weight =
                firstNonEmpty(
                        baike != null ? baike.weight : "",
                        soBaike != null ? soBaike.weight : "",
                        douban != null ? douban.weight : "");
        String measurements =
                firstNonEmpty(
                        baike != null ? baike.measurements : "",
                        soBaike != null ? soBaike.measurements : "",
                        douban != null ? douban.measurements : "");
        String bloodType =
                firstNonEmpty(
                        baike != null ? baike.bloodType : "",
                        soBaike != null ? soBaike.bloodType : "",
                        douban != null ? douban.bloodType : "");
        String constellation =
                firstNonEmpty(
                        baike != null ? baike.constellation : "",
                        soBaike != null ? soBaike.constellation : "",
                        douban != null ? douban.constellation : "",
                        inferConstellation(birthday));
        String mbti =
                firstNonEmpty(
                        baike != null ? baike.mbti : "",
                        soBaike != null ? soBaike.mbti : "",
                        douban != null ? douban.mbti : "");

        // Pick richest non-truncated Chinese biography
        String biography = pickBestChineseBiography(douban, baike, tmdb, soBaike);
        String almaMater =
                firstNonEmpty(
                        baike != null ? baike.almaMater : "",
                        soBaike != null ? soBaike.almaMater : "",
                        douban != null ? douban.almaMater : "",
                        extractAlmaMaterFromBio(biography));
        String subtitle =
                formatActorSubtitleName(name, rawForeign, nationality, birthplace, biography);

        // Merge official studio hero photos first, then gallery portraits & stills
        List<ActorHeroPhoto> mergedPhotos = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();
        PartialBundle[] photoSources = {tmdb, baike, douban};
        for (PartialBundle b : photoSources) {
            if (b == null) continue;
            for (ActorHeroPhoto p : b.heroPhotos) {
                if (p.isOfficialStudio() && !p.url.isEmpty() && seenUrls.add(p.url)) {
                    mergedPhotos.add(p);
                }
            }
        }
        for (PartialBundle b : new PartialBundle[] {douban, tmdb, baike}) {
            if (b == null) continue;
            for (ActorHeroPhoto p : b.heroPhotos) {
                if (!p.isOfficialStudio() && !p.url.isEmpty() && seenUrls.add(p.url)) {
                    mergedPhotos.add(p);
                }
            }
        }
        String seedHd = upgradeToHdPhotoUrl(seed.avatarUrl, true);
        if (!seedHd.isEmpty() && seenUrls.add(seedHd)) {
            mergedPhotos.add(new ActorHeroPhoto(seedHd, 720, 1020, "seed", 0.05));
        }

        String avatarUrl =
                firstNonEmpty(
                        douban != null ? douban.avatarUrl : "",
                        tmdb != null ? tmdb.avatarUrl : "",
                        baike != null ? baike.avatarUrl : "",
                        normalizePortraitUrl(seed.avatarUrl),
                        mergedPhotos.isEmpty() ? "" : mergedPhotos.get(0).url);

        Map<String, String> roleOverrides = new HashMap<>();
        if (baike != null) roleOverrides.putAll(baike.roleOverrides);
        if (douban != null) {
            for (Map.Entry<String, String> e : douban.roleOverrides.entrySet()) {
                if (!roleOverrides.containsKey(e.getKey())) {
                    roleOverrides.put(e.getKey(), e.getValue());
                }
            }
        }
        extractBioWorkRoles(biography, roleOverrides);

        // Merge filmography across Douban + TMDB deduplicating by normalized work title
        List<ActorWorkItem> mergedWorks = new ArrayList<>();
        Map<String, Integer> idxByNorm = new HashMap<>();
        for (PartialBundle src : new PartialBundle[] {douban, tmdb}) {
            if (src == null) continue;
            for (ActorWorkItem item : src.works) {
                String norm = normalizeWorkTitleKey(item.title);
                if (norm.isEmpty()) continue;
                String role = item.roleText;
                if (item.category != WORK_CAT_VARIETY
                        && (role.isEmpty() || "主演".equals(role) || "演员".equals(role))) {
                    String ov = roleOverrides.get(norm);
                    if (ov != null && !ov.isEmpty()) role = ov;
                }
                Integer existingIdx = idxByNorm.get(norm);
                if (existingIdx != null) {
                    ActorWorkItem prev = mergedWorks.get(existingIdx);
                    String nextPoster = !prev.posterUrl.isEmpty() ? prev.posterUrl : item.posterUrl;
                    String nextYear = !prev.year.isEmpty() ? prev.year : item.year;
                    String nextRel =
                            prev.releaseDate.length() >= item.releaseDate.length()
                                    ? prev.releaseDate
                                    : item.releaseDate;
                    String nextRole =
                            ("主演".equals(prev.roleText) && !"主演".equals(role) && !role.isEmpty())
                                    ? role
                                    : prev.roleText;
                    mergedWorks.set(
                            existingIdx,
                            new ActorWorkItem(
                                    prev.id,
                                    prev.title,
                                    nextRole,
                                    nextPoster,
                                    nextYear,
                                    nextRel,
                                    Math.max(prev.popularity, item.popularity),
                                    Math.max(prev.rating, item.rating),
                                    prev.category));
                } else {
                    idxByNorm.put(norm, mergedWorks.size());
                    mergedWorks.add(
                            new ActorWorkItem(
                                    item.id,
                                    item.title,
                                    role,
                                    item.posterUrl,
                                    item.year,
                                    item.releaseDate,
                                    item.popularity,
                                    item.rating,
                                    item.category));
                }
            }
        }

        return new ActorProfileDetail(
                name,
                subtitle,
                profession,
                birthday,
                birthplace,
                almaMater,
                height,
                weight,
                measurements,
                bloodType,
                constellation,
                mbti,
                biography,
                avatarUrl,
                mergedPhotos,
                mergedWorks);
    }

    // =========================================================================
    // 4. Internal Helpers
    // =========================================================================

    private static void ingestKeyVal(String rawKey, String rawVal, PartialBundle out) {
        if (rawKey == null || rawVal == null) return;
        String k =
                rawKey.replace("　", "").replace(" ", "").replace("：", "").replace(":", "").trim();
        String v = rawVal.trim();
        if (k.isEmpty() || v.isEmpty()) return;
        String ku = k.toUpperCase(Locale.ROOT);
        if ((k.contains("外文") || k.contains("英文")) && out.foreignName.isEmpty()) {
            out.foreignName = v;
        } else if (k.contains("国籍") && out.nationality.isEmpty()) {
            out.nationality = v;
        } else if (k.contains("职业") && out.profession.isEmpty()) {
            out.profession = v;
        } else if ((k.contains("出生日期") || "出生".equals(k) || "生日".equals(k))
                && out.birthday.isEmpty()) {
            out.birthday = v;
        } else if ((k.contains("出生地") || k.contains("籍贯")) && out.birthplace.isEmpty()) {
            out.birthplace = v;
        } else if (k.contains("星座") && out.constellation.isEmpty()) {
            out.constellation = v;
        } else if (k.contains("身高") && out.height.isEmpty()) {
            out.height = normalizeUnit(v, "cm");
        } else if (k.contains("体重") && out.weight.isEmpty()) {
            out.weight = normalizeUnit(v, "kg");
        } else if ((k.contains("三围") || k.contains("胸围")) && out.measurements.isEmpty()) {
            out.measurements = v;
        } else if (k.contains("血型") && out.bloodType.isEmpty()) {
            out.bloodType =
                    v.endsWith("型")
                            ? v
                            : (v.length() <= 3 ? (v.toUpperCase(Locale.ROOT) + "型") : v);
        } else if ((ku.contains("MBTI") || k.contains("人格类型")) && out.mbti.isEmpty()) {
            out.mbti = v.toUpperCase(Locale.ROOT);
        } else if ((k.contains("毕业院校") || k.contains("毕业学校") || "院校".equals(k) || "母校".equals(k))
                && out.almaMater.isEmpty()) {
            out.almaMater = v;
        }
    }

    private static String normalizeUnit(String raw, String unit) {
        String s = raw.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.contains("cm") || lower.contains("kg") || s.contains("厘米") || s.contains("公斤")) {
            s = s.replace("厘米", " cm").replace("公斤", " kg").replaceAll("(?i)\\s*(cm|kg)", " $1");
            return s.replaceAll("\\s{2,}", " ").trim();
        }
        if (s.matches("\\d+(?:\\.\\d+)?")) {
            return s + " " + unit;
        }
        return s;
    }

    private static String pickBestChineseBiography(PartialBundle... bundles) {
        String bestFull = "";
        String bestAny = "";
        for (PartialBundle b : bundles) {
            if (b == null || b.biography == null) continue;
            String s = b.biography.trim();
            if (s.isEmpty()) continue;
            if (s.length() > bestAny.length()) bestAny = s;
            if (containsCjk(s) && !s.endsWith("...") && !s.endsWith("…")) {
                if (s.length() > bestFull.length()) bestFull = s;
            }
        }
        return bestFull.length() >= 40 ? bestFull : bestAny;
    }

    private static String extractAlmaMaterFromBio(String bio) {
        if (bio == null || bio.isEmpty()) return "";
        Matcher m = Pattern.compile("毕业于([\\u4e00-\\u9fa5]{3,16}?(?:学院|大学|学校|戏校))").matcher(bio);
        return m.find() ? m.group(1) : "";
    }

    private static void extractBioWorkRoles(String bio, Map<String, String> target) {
        if (bio == null || bio.isEmpty() || target == null) return;
        Matcher m = BIO_WORK_ROLE_RE.matcher(bio);
        while (m.find()) {
            String wTitle = normalizeWorkTitleKey(m.group(1));
            String role = sanitizeChineseWorkRole("饰 " + m.group(2), false);
            if (!wTitle.isEmpty()
                    && (role.startsWith("饰 ") || role.startsWith("配音 "))
                    && !target.containsKey(wTitle)) {
                target.put(wTitle, role);
            }
        }
    }

    private static int inferWorkCategory(String mediaOrSubType, String cleanRole, String metaText) {
        String m = (mediaOrSubType == null ? "" : mediaOrSubType).toLowerCase(Locale.ROOT);
        String meta = (metaText == null ? "" : metaText).toLowerCase(Locale.ROOT);
        if (meta.contains("真人秀")
                || meta.contains("脱口秀")
                || meta.contains("综艺")
                || meta.contains("选秀")
                || meta.contains("歌舞晚会")) {
            return WORK_CAT_VARIETY;
        }
        if (("tv".equals(m) || "series".equals(m))
                && "本人".equals(cleanRole)
                && !meta.contains("纪录")) {
            return WORK_CAT_VARIETY;
        }
        return ("tv".equals(m) || "series".equals(m)) ? WORK_CAT_SERIES : WORK_CAT_MOVIE;
    }

    private static boolean shouldExcludeSpuriousWork(
            String title, int category, String cleanRole, String cardSubtitle) {
        if (title == null || title.trim().isEmpty()) return true;
        for (String kw : GALA_EXCLUDE_KEYWORDS) {
            if (title.contains(kw)) return true;
        }
        return (title.contains("春晚") || title.contains("联欢晚会"))
                && (category == WORK_CAT_VARIETY
                        || "本人".equals(cleanRole)
                        || (cardSubtitle != null && cardSubtitle.contains("晚会")));
    }

    private static boolean hasTmdbVarietyGenre(JSONArray gids) {
        if (gids == null) return false;
        for (int i = 0; i < gids.length(); i++) {
            int g = gids.optInt(i, 0);
            if (g == 10764 || g == 10767 || g == 10763) return true;
        }
        return false;
    }

    private static String lookupDoubanSubjectId(String cleanTitle, String cleanYear) {
        try {
            String enc = URLEncoder.encode(cleanTitle, "UTF-8");
            String body =
                    fetchHttpText(
                            "https://movie.douban.com/j/subject_suggest?q=" + enc,
                            "https://movie.douban.com/",
                            false);
            if (body != null && body.trim().startsWith("[")) {
                JSONArray arr = new JSONArray(body);
                String fallback = "";
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it == null || "celebrity".equalsIgnoreCase(it.optString("type", "")))
                        continue;
                    String sid = it.optString("id", "").trim();
                    String t = it.optString("title", "").trim();
                    String y = it.optString("year", "").trim();
                    if (sid.isEmpty()) continue;
                    if (t.equals(cleanTitle) && (!cleanYear.isEmpty() && cleanYear.equals(y))) {
                        return sid;
                    }
                    if (fallback.isEmpty() && (t.equals(cleanTitle) || t.contains(cleanTitle))) {
                        fallback = sid;
                    }
                }
                if (!fallback.isEmpty()) return fallback;
            }
            String wxBody =
                    fetchHttpText(
                            "https://m.douban.com/rexxar/api/v2/search/weixin?q="
                                    + enc
                                    + "&count=6",
                            "https://m.douban.com/",
                            true);
            if (wxBody != null && wxBody.trim().startsWith("{")) {
                JSONArray items = new JSONObject(wxBody).optJSONArray("items");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject entry = items.optJSONObject(i);
                        if (entry == null) continue;
                        String tt = entry.optString("target_type", "");
                        if ("celebrity".equalsIgnoreCase(tt)) continue;
                        JSONObject target = entry.optJSONObject("target");
                        if (target == null) target = entry;
                        String sid = target.optString("id", "").trim();
                        String t = target.optString("title", "").trim();
                        if (!sid.isEmpty() && (t.equals(cleanTitle) || t.contains(cleanTitle))) {
                            return sid;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String lookupDoubanCelebrityId(String actorName) {
        if (actorName == null || actorName.trim().isEmpty()) return "";
        String clean = actorName.trim();
        try {
            String enc = URLEncoder.encode(clean, "UTF-8");
            String body =
                    fetchHttpText(
                            "https://movie.douban.com/j/subject_suggest?q=" + enc,
                            "https://movie.douban.com/",
                            false);
            if (body != null && body.trim().startsWith("[")) {
                JSONArray arr = new JSONArray(body);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it != null
                            && "celebrity".equalsIgnoreCase(it.optString("type", ""))
                            && clean.equals(it.optString("title", "").trim())) {
                        String cid = it.optString("id", "").trim();
                        if (!cid.isEmpty()) return cid;
                    }
                }
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it == null || !"celebrity".equalsIgnoreCase(it.optString("type", "")))
                        continue;
                    String title = it.optString("title", "").trim();
                    String cid = it.optString("id", "").trim();
                    if (!cid.isEmpty()
                            && (title.startsWith(clean + "·") || title.startsWith(clean + " "))) {
                        return cid;
                    }
                }
            }
            String wxBody =
                    fetchHttpText(
                            "https://m.douban.com/rexxar/api/v2/search/weixin?q="
                                    + enc
                                    + "&count=8",
                            "https://m.douban.com/",
                            true);
            if (wxBody != null && wxBody.trim().startsWith("{")) {
                JSONArray items = new JSONObject(wxBody).optJSONArray("items");
                if (items != null) {
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject entry = items.optJSONObject(i);
                        if (entry == null) continue;
                        String tt = entry.optString("target_type", "").toLowerCase(Locale.ROOT);
                        JSONObject target = entry.optJSONObject("target");
                        if (target == null) target = entry;
                        String nm =
                                firstNonEmpty(
                                        target.optString("name", ""),
                                        target.optString("title", ""));
                        String cid = target.optString("id", "").trim();
                        if ("celebrity".equals(tt) && !cid.isEmpty() && clean.equals(nm)) {
                            return cid;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String fetchHttpText(String url, String referer, boolean mobileUa) {
        try {
            Request.Builder rb =
                    new Request.Builder()
                            .url(url)
                            .header("User-Agent", mobileUa ? MOBILE_UA : DESKTOP_UA)
                            .header("Accept", "application/json, text/html, */*;q=0.8");
            if (referer != null && !referer.isEmpty()) {
                rb.header("Referer", referer);
            }
            if (url.contains("douban.com")) {
                rb.header("Cookie", "bid=" + DOUBAN_BID);
            }
            try (Response resp = httpClient().newCall(rb.build()).execute()) {
                if (!resp.isSuccessful()) return "";
                ResponseBody body = resp.body();
                return body == null ? "" : body.string();
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String joinJsonValueArray(JSONArray arr) {
        if (arr == null || arr.length() == 0) return "";
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            String s = cleanHtmlText(arr.optString(i, ""));
            if (!s.isEmpty()) seen.add(s);
        }
        StringBuilder sb = new StringBuilder();
        for (String s : seen) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(s);
        }
        return sb.toString();
    }

    private static boolean hasAnyAvatar(List<CastMember> list) {
        if (list == null) return false;
        for (CastMember m : list) {
            if (m != null && !m.avatarUrl.isEmpty()) return true;
        }
        return false;
    }

    private static String normalizeWorkTitleKey(String title) {
        if (title == null) return "";
        return title.replaceAll("[\\s·:：\\-—_,.，。!！?？《》「」()（）\\[\\]【】]+", "")
                .toLowerCase(Locale.ROOT);
    }

    private static String extractYear4(String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = FOUR_DIGIT_YEAR_RE.matcher(text);
        return m.find() ? m.group(1) : "";
    }

    private static int parseWorkYear(String year, String fallbackDate) {
        String y = extractYear4(year);
        if (y.isEmpty()) y = extractYear4(fallbackDate);
        if (y.isEmpty()) return 0;
        try {
            return Integer.parseInt(y);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String firstNonEmpty(String... vals) {
        if (vals == null) return "";
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    private static String capitalizeWord(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.length() == 1) return s.toUpperCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1).toLowerCase(Locale.ROOT);
    }

    private static boolean isPureChineseName(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '·') continue;
            if (c < 0x4E00 || c > 0x9FFF) return false;
        }
        return true;
    }

    private static boolean containsCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    private static boolean containsHangulOrKana(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x3040 && c <= 0x30FF) || (c >= 0xAC00 && c <= 0xD7AF)) return true;
        }
        return false;
    }
}
