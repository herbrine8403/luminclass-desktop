using System.Reflection;

namespace LuminClass.Bridge;

/// <summary>
/// 用反射读 ClassIsland 的课堂状态。
///
/// 为什么不直接调 <c>ILessonsService</c>：属性名在 2.1.x 小版本之间偶尔会动，
/// 反射最差只是读不到、降级为 unknown，而不是让插件加载失败进不去 ClassIsland。
///
/// 「上课 / 课间」按可靠度依次看：
///   1. <c>CurrentState</c>（TimeState 枚举：OnClass / Breaking / PrepareOnClass / AfterSchool / None）
///   2. <c>CurrentTimeLayoutItem.TimeType</c>（int：0 上课 / 1 课间 / 2 分割线 / 3 行动）
///   3. 布尔标记（IsLessonActive 之类，老版本才有）
///   4. 当前时间点起止区间
///   5. 科目名非空（最弱）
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

    private static readonly string[] SubjectProps = { "CurrentSubject", "Subject", "CurrentSubjectName", "SubjectName" };
    private static readonly string[] IndexProps = { "CurrentSelectedIndex", "CurrentLessonIndex", "LessonIndex", "CurrentIndex" };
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

            var lessons = Reflect.Service(sp, "LessonsService");
            if (lessons is null) return Unknown("lessons-service-missing");

            var item = Reflect.Prop(lessons, "CurrentTimeLayoutItem");
            var subject = ReadSubject(lessons, item);
            var (phase, reason) = DecidePhase(lessons, item, subject);

            var start = Reflect.Clock(Reflect.Prop(item, "StartTime"));
            var end = Reflect.Clock(Reflect.Prop(item, "EndTime"));

            // 课间时 CurrentSubject 是「课间休息」这类名字，不能当科目用
            if (phase != "lesson") subject = null;

            var index = 0;
            if (phase == "lesson")
            {
                index = MatchIndex(start) ?? LayoutIndexAsLesson(lessons, item);
            }

            var remaining = ReadRemaining(lessons, phase);

            // 科目/节次读不到时，用今天的课表按当前时间补上
            if (string.IsNullOrWhiteSpace(subject) || index <= 0)
            {
                var hit = MatchSchedule(DateTime.Now);
                if (hit is not null)
                {
                    if (string.IsNullOrWhiteSpace(subject)) subject = hit.Subject;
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
    /// 判「现在是不是在上课」。每个结论都带 [PhaseReason]：
    /// 现场只发一张截图时，能直接看出是哪一层做的决定。
    /// </summary>
    private static (string Phase, string Reason) DecidePhase(object lessons, object? item, string? subject)
    {
        var start = Reflect.Clock(Reflect.Prop(item, "StartTime"));
        var end = Reflect.Clock(Reflect.Prop(item, "EndTime"));

        // 没有当前时间点时 ClassIsland 给的是 TimeLayoutItem.Empty（00:00–00:00，TimeType 默认 0），
        // 直接看 TimeType 会把任何时刻都判成「在上课」，所以空项要先排除。
        var usableItem = item is not null && start is not null && end is not null && start != end;

        // 1. CurrentState：ClassIsland 自己的权威状态
        var raw = Reflect.Prop(lessons, "CurrentState");
        if (raw is Enum)
        {
            var name = raw.ToString() ?? "";
            var low = name.ToLowerInvariant();
            if (low.Contains("onclass")) return ("lesson", "state:" + name);
            if (low.Contains("break") || low.Contains("prepar") || low.Contains("after") || low == "none")
                return ("break", "state:" + name);
        }

        // 2. 当前时间点类型
        if (usableItem)
        {
            var type = Reflect.IsLessonType(item);
            if (type is bool isLesson)
            {
                var rawType = Reflect.Prop(item, "TimeType")?.ToString() ?? "?";
                return (isLesson ? "lesson" : "break", "item-type:" + rawType);
            }
        }

        // 3. 布尔标记
        foreach (var flag in ActiveFlags)
        {
            if (Reflect.Bool(Reflect.Prop(lessons, flag)) is bool b) return (b ? "lesson" : "break", "flag:" + flag);
            if (Reflect.Bool(Reflect.Prop(item, flag)) is bool b2) return (b2 ? "lesson" : "break", "flag:" + flag);
        }

        // 4. 时间兜底：起止都有就看现在在不在区间里
        if (usableItem
            && TimeSpan.TryParse(start, out var s) && TimeSpan.TryParse(end, out var e)
            && e > s)
        {
            var now = DateTime.Now.TimeOfDay;
            return (now >= s && now <= e) ? ("lesson", "clock") : ("break", "clock");
        }

        // 5. 最弱的证据：只有科目名
        if (!string.IsNullOrWhiteSpace(subject)) return ("lesson", "subject");

        return ("break", "none");
    }

    private static string? ReadSubject(object lessons, object? item)
    {
        foreach (var prop in SubjectProps)
        {
            var value = Reflect.Prop(lessons, prop);
            // CurrentSubject 是 Subject 对象，名字在 Name 上
            var name = Reflect.Str(value) ?? Reflect.Str(Reflect.Prop(value, "Name"));
            if (name is not null) return name;
        }

        foreach (var prop in new[] { "Subject", "ClassName", "Name" })
        {
            var name = Reflect.Str(Reflect.Prop(item, prop));
            if (name is not null) return name;
        }
        return null;
    }

    /// <summary>
    /// 剩余秒数。ClassIsland 的命名反直觉但文档写得很清楚：
    /// <c>OnClassLeftTime</c> 是「距上课」，<c>OnBreakingTimeLeftTime</c> 是「距下课」。
    /// </summary>
    private static int ReadRemaining(object lessons, string phase)
    {
        var prop = phase == "lesson" ? "OnBreakingTimeLeftTime" : "OnClassLeftTime";
        if (Reflect.Prop(lessons, prop) is TimeSpan span && span > TimeSpan.Zero) return (int)span.TotalSeconds;

        // 老版本 / 其它字段名
        foreach (var name in RemainingProps)
        {
            var value = Reflect.Prop(lessons, name);
            var seconds = value switch
            {
                int i => i,
                TimeSpan ts => (int)ts.TotalSeconds,
                _ => Reflect.Int(value)
            };
            if (seconds > 0) return seconds;
        }
        return 0;
    }

    /// <summary>用当前时间点的开始时刻去课表里对节次，比 CurrentSelectedIndex 可靠（那个含课间）。</summary>
    private static int? MatchIndex(string? start)
    {
        if (string.IsNullOrWhiteSpace(start)) return null;
        var schedule = LoadSchedule(DateTime.Now);
        var hit = schedule?.Lessons.FirstOrDefault(l => l.Start == start);
        return hit?.Index is > 0 ? hit.Index : null;
    }

    /// <summary>
    /// 课表没有时，把「时间表里的位置」换算成「第几节课」：
    /// 数一数它前面有几个上课项。读不到课表就只能靠这个，总比报 1 强。
    /// </summary>
    private static int LayoutIndexAsLesson(object lessons, object? item)
    {
        // 没有这个属性时不能当成 0，否则会数出「第 1 节」
        var rawIndex = Reflect.Prop(lessons, "CurrentSelectedIndex");
        if (rawIndex is null) return 0;

        var selected = Reflect.Int(rawIndex);
        if (selected < 0) return 0;

        var plan = Reflect.Prop(lessons, "CurrentClassPlan");
        var layout = Reflect.Prop(plan, "TimeLayout");
        var items = Reflect.Items(Reflect.Prop(layout, "Layouts"));
        if (items.Count == 0 || selected >= items.Count) return 0;

        var count = 0;
        for (var i = 0; i <= selected; i++)
        {
            if (Reflect.IsLessonType(items[i]) != false) count++;
        }
        return count;
    }

    /// <summary>按当前时刻在今天的课表里找一节，用来补科目和节次。</summary>
    private static ScheduleProbe.Lesson? MatchSchedule(DateTime now)
    {
        var schedule = LoadSchedule(now);
        if (schedule is null) return null;

        var hhmm = now.ToString("HH:mm");
        return schedule.Lessons.FirstOrDefault(
            l => string.CompareOrdinal(l.Start, hhmm) <= 0 && string.CompareOrdinal(l.End, hhmm) >= 0);
    }

    private static ScheduleProbe.Result? LoadSchedule(DateTime now)
    {
        if (_schedule is null || (now - _scheduleAt).TotalSeconds > 60)
        {
            _schedule = ScheduleProbe.Read();
            _scheduleAt = now;
        }
        return _schedule;
    }

    /// <summary>把发现到的服务、属性和原始值一并吐出来，方便按真实版本适配。</summary>
    public static object Dump()
    {
        var sp = ProbeHostedService.Provider;
        var services = new List<object>();

        if (sp is not null)
        {
            foreach (var keyword in new[] { "LessonsService", "ProfileService", "SettingsService" })
            {
                var svc = Reflect.Service(sp, keyword);
                if (svc is null) continue;
                services.Add(new
                {
                    keyword,
                    type = svc.GetType().FullName,
                    properties = svc.GetType()
                        .GetProperties(BindingFlags.Public | BindingFlags.Instance)
                        .Select(p => p.Name)
                        .Take(120)
                        .ToArray()
                });
            }
        }

        var lessons = sp is null ? null : Reflect.Service(sp, "LessonsService");
        var profile = sp is null ? null : Reflect.Prop(Reflect.Service(sp, "ProfileService"), "Profile");

        var stateProps = lessons?.GetType()
            .GetProperties(BindingFlags.Public | BindingFlags.Instance)
            .Select(p => new { name = p.Name, type = p.PropertyType.Name, value = SafeValue(p, lessons) })
            .ToArray();

        return new
        {
            provider = sp is not null,
            hostServices = ProbeHostedService.HostServices?.Count ?? 0,
            services,
            stateProperties = stateProps,
            profile = profile is null ? null : new
            {
                classPlans = Reflect.Items(Reflect.Prop(profile, "ClassPlans")).Count,
                timeLayouts = Reflect.Items(Reflect.Prop(profile, "TimeLayouts")).Count,
                subjects = Reflect.Items(Reflect.Prop(profile, "Subjects")).Count
            },
            current = Read(),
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

    private static LessonState Unknown(string reason) =>
        new("unknown", null, 0, 0, null, null, reason, 0, reason);
}
