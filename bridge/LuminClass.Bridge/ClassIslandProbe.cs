using System.Collections.Concurrent;
using System.Reflection;

namespace LuminClass.Bridge;

/// <summary>
/// 用反射读 ClassIsland 的课堂状态。
///
/// 为什么不直接调 <c>ILessonsService</c>：我们没法在开发机上装 ClassIsland，
/// 也就没法对着每个 2.1.x 小版本验证编译期 API。反射虽然啰嗦，但插件在任何
/// 2.1.x 上都能装上、都能跑，读不到属性时降级为 unknown，而不是「加载失败」。
///
/// 0.2.2 起「上课 / 课间」不再靠「有没有科目名」猜。那个办法在真实教室机上直接翻车：
/// ClassIsland 明明在放物理课，插件读不到 CurrentSubject，于是回一个 break，
/// 桌面端界面就出现「正在上课却显示课间」。现在按优先级看四个信号：
///   1. CurrentState 的枚举名（OnClass / Breaking / PreparingClass）
///   2. CurrentTimeLayoutItem 的 TimeType（Class / Break）
///   3. IsLessonActive 之类的布尔标记
///   4. 当前时间是否落在这一项的起止之间
/// 只有全都没有时，才退回「科目名非空」这条最弱的证据。
/// </summary>
public static class ClassIslandProbe
{
    public sealed record LessonState(
        string Phase,
        string? Subject,
        int Index,
        int RemainingSeconds,
        string? LessonStart,
        string? LessonEnd,
        string? Source,
        long Revision = 0,
        string PhaseReason = "none");

    private static readonly ConcurrentDictionary<string, object?> Cache = new();
    private static readonly string[] SubjectProps = { "CurrentSubject", "Subject", "CurrentSubjectName", "SubjectName" };
    private static readonly string[] IndexProps = { "CurrentLessonIndex", "LessonIndex", "CurrentIndex" };
    private static readonly string[] RemainingProps = { "RemainingSeconds", "RemainingTime", "Remaining" };
    private static readonly string[] ActiveFlags = { "IsLessonActive", "IsOnClass", "IsClassActive", "IsClassPlanActive" };

    /// <summary>状态变更序号：phase / 节次 / 科目任意一个变了就 +1。</summary>
    private static long _revision;
    private static string _lastSignature = "";

    /// <summary>课表只做科目兜底查询，没必要每次 /v1/state 都反射扫一遍。</summary>
    private static ScheduleProbe.Result? _schedule;
    private static DateTime _scheduleAt = DateTime.MinValue;

    public static LessonState Read()
    {
        var state = ReadCore();
        var signature = $"{state.Phase}|{state.Index}|{state.Subject}";
        if (signature != _lastSignature)
        {
            _lastSignature = signature;
            Interlocked.Increment(ref _revision);
        }
        return state with { Revision = _revision };
    }

    private static LessonState ReadCore()
    {
        try
        {
            var sp = ProbeHostedService.Provider;
            if (sp is null) return Unknown("provider-null");

            var lessons = ResolveService(sp, "LessonsService");
            if (lessons is null) return Unknown("lessons-service-missing");

            var current = ReadProp(lessons, "CurrentState") ?? lessons;
            var item = ReadProp(current, "CurrentTimeLayoutItem") ?? ReadProp(lessons, "CurrentTimeLayoutItem");

            var subject = ReadSubject(current, lessons, item);
            var index = ReadIndex(lessons, current, item);
            var remaining = ReadRemaining(lessons, current);
            ReadTimes(item, out var start, out var end);

            var (phase, reason) = DecidePhase(current, lessons, item, subject, start, end);

            // 科目/节次读不到时，用课表按当前时间补。课表本身读不到就返回 null，
            // 桌面端会用「第 N 节」占位，至少不影响开录。
            if (string.IsNullOrWhiteSpace(subject) || index <= 0)
            {
                var hit = MatchSchedule(DateTime.Now);
                if (hit is not null)
                {
                    subject ??= hit.Subject;
                    if (index <= 0) index = hit.Index;
                    if (start is null) start = hit.Start;
                    if (end is null) end = hit.End;
                }
            }

            return new LessonState(phase, subject, index, Math.Max(0, remaining), start, end,
                lessons.GetType().FullName, 0, reason);
        }
        catch (Exception ex)
        {
            return Unknown("error:" + ex.GetType().Name);
        }
    }

    /// <summary>
    /// 判「现在是不是在上课」。
    ///
    /// 每个信号都带进 [PhaseReason]：现场只发一张截图时，能直接看出是哪一层做的决定，
    /// 不用再让对方去跑 /v1/dump。
    /// </summary>
    private static (string Phase, string Reason) DecidePhase(
        object current, object lessons, object? item,
        string? subject, string? start, string? end)
    {
        // 1. LessonState 枚举：ClassIsland 的权威状态
        var raw = ReadProp(current, "State") ?? ReadProp(lessons, "CurrentState");
        if (raw is Enum)
        {
            var name = raw.ToString() ?? "";
            var low = name.ToLowerInvariant();
            if (low.Contains("onclass") || low.Contains("inclass") || low == "class")
                return ("lesson", "state-enum:" + name);
            if (low.Contains("break") || low.Contains("rest") || low.Contains("prepar")
                || low.Contains("none") || low.Contains("idle"))
                return ("break", "state-enum:" + name);
        }

        // 2. 当前时间轴项的类型：这一项本来就是「课」还是「课间」
        var type = (ReadProp(item, "TimeType")?.ToString() ?? "").ToLowerInvariant();
        if (type.Length > 0)
        {
            if (type.Contains("class") || type.Contains("study") || type.Contains("course"))
                return ("lesson", "item-type:" + type);
            if (type.Contains("break") || type.Contains("rest") || type.Contains("recess"))
                return ("break", "item-type:" + type);
        }

        // 3. 布尔标记
        foreach (var flag in ActiveFlags)
        {
            if (ReadProp(current, flag) is bool b) return (b ? "lesson" : "break", "active-flag:" + flag);
            if (ReadProp(lessons, flag) is bool b2) return (b2 ? "lesson" : "break", "active-flag:" + flag);
        }

        // 4. 时间兜底：起止都有就看现在在不在区间里
        if (TimeSpan.TryParse(start, out var s) && TimeSpan.TryParse(end, out var e))
        {
            var now = DateTime.Now.TimeOfDay;
            return (now >= s && now <= e) ? ("lesson", "clock") : ("break", "clock");
        }

        // 5. 最弱的证据：只有科目名。以前这是唯一依据，现在放到最后。
        if (!string.IsNullOrWhiteSpace(subject)) return ("lesson", "subject");

        return ("break", "none");
    }

    private static string? ReadSubject(object current, object lessons, object? item)
    {
        foreach (var p in SubjectProps)
        {
            var s = AsSubjectName(ReadProp(current, p) ?? ReadProp(lessons, p));
            if (s is not null) return s;
        }

        // 有些版本把科目挂在当前时间轴项上
        foreach (var p in new[] { "Subject", "ClassName", "Name" })
        {
            var s = AsSubjectName(ReadProp(item, p));
            if (s is not null) return s;
        }
        return null;
    }

    private static int ReadIndex(object lessons, object current, object? item)
    {
        var indexObj = IndexProps.Select(p => ReadProp(lessons, p) ?? ReadProp(current, p))
            .FirstOrDefault(v => v is int or string);
        var index = ToInt(indexObj);
        if (index > 0) return index;

        return ToInt(ReadProp(item, "Index"));
    }

    private static int ReadRemaining(object lessons, object current)
    {
        foreach (var p in RemainingProps)
        {
            var v = ReadProp(lessons, p) ?? ReadProp(current, p);
            if (v is null) continue;
            var seconds = v switch
            {
                int i => i,
                TimeSpan ts => (int)ts.TotalSeconds,
                _ => ToInt(v)
            };
            if (seconds > 0) return seconds;
        }
        return 0;
    }

    private static void ReadTimes(object? item, out string? start, out string? end)
    {
        start = null;
        end = null;
        if (item is null) return;
        start = TimeOf(item, "StartTime");
        end = TimeOf(item, "EndTime");
    }

    /// <summary>按当前时刻在今天的课表里找一节，用来补科目和节次。</summary>
    private static ScheduleProbe.Lesson? MatchSchedule(DateTime now)
    {
        var schedule = _schedule;
        if (schedule is null || (now - _scheduleAt).TotalSeconds > 60)
        {
            schedule = ScheduleProbe.Read();
            _schedule = schedule;
            _scheduleAt = now;
        }
        var hhmm = now.ToString("HH:mm");
        return schedule.Lessons.FirstOrDefault(
            l => string.CompareOrdinal(l.Start, hhmm) <= 0 && string.CompareOrdinal(l.End, hhmm) >= 0);
    }

    /// <summary>把发现到的服务、属性和原始值一并吐出来，方便按真实版本适配。</summary>
    public static object Dump()
    {
        var sp = ProbeHostedService.Provider;
        var services = new List<object>();
        var props = new Dictionary<string, string[]>();

        foreach (var asm in SafeAssemblies())
        {
            foreach (var t in SafeTypes(asm))
            {
                if (!t.Name.Contains("Service", StringComparison.Ordinal)) continue;
                if (!t.Name.Contains("Lessons") && !t.Name.Contains("Profile") && !t.Name.Contains("ClassPlan")) continue;
                try
                {
                    var svc = sp?.GetService(t);
                    if (svc is null) continue;
                    services.Add(new { type = t.FullName, impl = svc.GetType().FullName });
                    props[t.FullName ?? t.Name] = svc.GetType()
                        .GetProperties(BindingFlags.Public | BindingFlags.Instance)
                        .Select(p => p.Name)
                        .Take(80)
                        .ToArray();
                }
                catch
                {
                    // 单个服务探测失败不影响整体
                }
            }
        }

        var lessons = sp is null ? null : ResolveService(sp, "LessonsService");
        var state = lessons is null ? null : ReadProp(lessons, "CurrentState");
        var stateProps = state?.GetType()
            .GetProperties(BindingFlags.Public | BindingFlags.Instance)
            .Select(p => new
            {
                name = p.Name,
                type = p.PropertyType.Name,
                value = SafeValue(p, state)
            })
            .ToArray();

        return new
        {
            provider = sp is not null,
            services,
            properties = props,
            stateProperties = stateProps,
            current = Read(),
            // 课表探测单独给一份，现场能一次看清「状态读到了、课表没读到」这类组合
            schedule = ScheduleProbe.Read()
        };
    }

    private static object? SafeValue(PropertyInfo p, object target)
    {
        try
        {
            var v = p.GetValue(target);
            return v switch
            {
                null => null,
                string s => s,
                int i => i,
                bool b => b,
                TimeSpan ts => ts.ToString(),
                Enum e => e.ToString(),
                _ => v.GetType().IsPrimitive ? v : v.GetType().Name
            };
        }
        catch
        {
            return null;
        }
    }

    private static IEnumerable<Assembly> SafeAssemblies()
    {
        foreach (var asm in AppDomain.CurrentDomain.GetAssemblies())
        {
            var name = asm.GetName().Name ?? "";
            if (name.StartsWith("ClassIsland", StringComparison.Ordinal)) yield return asm;
        }
    }

    private static IEnumerable<Type> SafeTypes(Assembly asm)
    {
        try
        {
            return asm.GetTypes();
        }
        catch (ReflectionTypeLoadException ex)
        {
            return ex.Types.Where(t => t is not null)!;
        }
        catch
        {
            return Array.Empty<Type>();
        }
    }

    private static object? ResolveService(IServiceProvider sp, string keyword)
    {
        if (Cache.TryGetValue(keyword, out var cached) && cached is not null) return cached;

        foreach (var asm in SafeAssemblies())
        {
            foreach (var t in SafeTypes(asm))
            {
                if (t.Name.Contains(keyword, StringComparison.Ordinal) is false) continue;
                if (t.IsAbstract || t.IsGenericTypeDefinition) continue;
                try
                {
                    var svc = sp.GetService(t);
                    if (svc is null) continue;
                    Cache[keyword] = svc;
                    return svc;
                }
                catch
                {
                    // 不是可解析的服务，继续找
                }
            }
        }
        return null;
    }

    private static object? ReadProp(object? target, string name)
    {
        if (target is null) return null;
        try
        {
            var p = target.GetType().GetProperty(name, BindingFlags.Public | BindingFlags.Instance);
            return p?.GetValue(target);
        }
        catch
        {
            return null;
        }
    }

    private static string? AsSubjectName(object? subject)
    {
        switch (subject)
        {
            case null:
                return null;
            case string s:
                return string.IsNullOrWhiteSpace(s) ? null : s;
        }

        foreach (var p in new[] { "Name", "SubjectName", "DisplayName" })
        {
            if (ReadProp(subject, p) is string s && !string.IsNullOrWhiteSpace(s)) return s;
        }
        return null;
    }

    private static string? TimeOf(object target, string prop)
    {
        var v = ReadProp(target, prop);
        return v switch
        {
            null => null,
            TimeSpan ts => ts.ToString(@"hh\:mm"),
            DateTime dt => dt.ToString("HH:mm"),
            string s => s,
            _ => null
        };
    }

    private static int ToInt(object? v) => v switch
    {
        int i => i,
        long l => (int)l,
        string s when int.TryParse(s, out var i) => i,
        _ => 0
    };

    private static LessonState Unknown(string reason) =>
        new("unknown", null, 0, 0, null, null, reason, 0, reason);
}
