namespace LuminClass.Bridge;

/// <summary>
/// 读 ClassIsland 今天这一天的课表。
///
/// 数据来源按可靠度排：
///   1. <c>ILessonsService.CurrentClassPlan</c>——ClassIsland 此刻真正在用的那份课表，
///      它自己已经处理过单双周轮换、临时课表，比我们猜准得多；
///   2. <c>GetClassPlanByDate(DateTime.Now)</c>；
///   3. <c>IProfileService.Profile</c> 里第一份带课的 ClassPlan。
///
/// 0.2.2 全部读空的原因有两个，都是「照着 1.x 的模型猜 2.x」：
///   · <c>ClassPlans</c>/<c>TimeLayouts</c>/<c>Subjects</c> 是
///     <c>ObservableDictionary&lt;Guid, T&gt;</c>，foreach 出来是 KeyValuePair，
///     拿它当 ClassPlan 读属性永远是 null；
///   · <c>ClassInfo</c> 上没有 <c>Name</c>，只有 <c>SubjectId</c>，
///     科目名要去 <c>Profile.Subjects</c> 里查；
///   · <c>TimeLayoutItem.TimeType</c> 是 int（0 上课 / 1 课间 / 2 分割线 / 3 行动），
///     不是 "Class"/"Break" 字符串。
///
/// 返回的 index 是「今天的第几节正课」（从 1 开始），与上课项在时间表里的位置一致。
/// </summary>
public static class ScheduleProbe
{
    public sealed record Lesson(int Index, string Subject, string Start, string End);

    public sealed record Result(string Date, List<Lesson> Lessons, string Note);

    public static Result Read()
    {
        var date = DateTime.Now.ToString("yyyy-MM-dd");
        try
        {
            var sp = ProbeHostedService.Provider;
            if (sp is null) return new(date, new(), "provider-null");

            var lessonsSvc = Reflect.Service(sp, "LessonsService");
            var profileSvc = Reflect.Service(sp, "ProfileService");
            var profile = Reflect.Prop(profileSvc, "Profile");

            var plan = Reflect.Prop(lessonsSvc, "CurrentClassPlan")
                       ?? Reflect.Call(lessonsSvc, "GetClassPlanByDate", DateTime.Now)
                       ?? PickPlan(profile);

            if (plan is null)
            {
                return new(date, new(), lessonsSvc is null ? "lessons-service-missing"
                    : profileSvc is null ? "profile-service-missing"
                    : "class-plan-missing");
            }

            // ClassPlan.TimeLayout 是计算属性（按 TimeLayoutId 从档案里找），
            // 理论上直接有；拿不到再自己找一遍。
            var layout = Reflect.Prop(plan, "TimeLayout") ?? FindLayout(profile, plan);
            if (layout is null) return new(date, new(), "time-layout-missing");

            var items = Reflect.Items(Reflect.Prop(layout, "Layouts"));
            if (items.Count == 0) items = Reflect.Items(Reflect.Prop(layout, "Items"));
            if (items.Count == 0) return new(date, new(), "layout-empty");

            var subjects = MapSubjects(profile, plan);
            var byId = SubjectIndex(profile);
            var lessons = Build(items, subjects, byId, out var unnamed);

            var note = lessons.Count == 0
                ? "lessons-empty"
                : unnamed == lessons.Count ? "subjects-missing" : "";

            return new(date, lessons, note);
        }
        catch (Exception ex)
        {
            return new(date, new(), "error:" + ex.GetType().Name);
        }
    }

    /// <summary>
    /// 把时间表摊成「第几节 · 科目 · 起止」。
    ///
    /// 只认 <c>TimeType == 0</c> 的项，并且用「第几个上课项」去对 <c>ClassInfo.Index</c>——
    /// ClassIsland 的 Index 本来就是这么定义的（它内部也是
    /// <c>Layouts.Where(i =&gt; i.TimeType == 0).ToList()[Index]</c>）。
    /// 以前按「时间表项位置」去对，午休、眼保健操这些课间项一插进来，科目就整体错位。
    /// </summary>
    private static List<Lesson> Build(
        List<object?> items, Dictionary<int, string> subjects, Dictionary<string, string> byId, out int unnamed)
    {
        var lessons = new List<Lesson>();
        var pos = 0;   // 第几个上课项，对应 ClassInfo.Index
        var seq = 0;   // 输出编号，从 1 开始
        unnamed = 0;

        foreach (var item in items)
        {
            // 认不出类型时按正课处理：宁可多一节，也不要把课整节丢掉
            if (Reflect.IsLessonType(item) == false) continue;

            var idx = pos++;
            var start = Reflect.Clock(Reflect.Prop(item, "StartTime"));
            var end = Reflect.Clock(Reflect.Prop(item, "EndTime"));

            // 起止读不到的这一项不进结果，但要先占掉 pos，否则后面的科目会往前串
            if (start is null || end is null) continue;

            seq++;
            var name = subjects.TryGetValue(idx, out var hit) ? hit : null;

            // 老师经常不逐节指定科目，只在时间表的这个时间点上设默认课程
            // （DefaultClassId）。ClassIsland 加载课表时会把空的 SubjectId 补上，
            // 但那是它的内部逻辑，读的时候多留一条路。
            if (string.IsNullOrWhiteSpace(name))
            {
                var defaultId = Reflect.Prop(item, "DefaultClassId")?.ToString();
                if (defaultId is not null && byId.TryGetValue(defaultId, out var fromLayout)) name = fromLayout;
            }

            string subject;
            if (!string.IsNullOrWhiteSpace(name))
            {
                subject = name!;
            }
            else
            {
                // 时间读到了、科目没读到：保留这一节。间接模式靠起止时间开关录，
                // 丢掉它等于整节课不录；科目可以之后再修。
                unnamed++;
                subject = "未命名";
            }

            lessons.Add(new Lesson(seq, subject, start, end));
        }

        return lessons;
    }

    /// <summary>Profile.Subjects 的 id → 名字，供 ClassInfo 和 DefaultClassId 共用。</summary>
    private static Dictionary<string, string> SubjectIndex(object? profile)
    {
        var byId = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var (key, subject) in Reflect.Pairs(Reflect.Prop(profile, "Subjects")))
        {
            var id = key?.ToString();
            var name = Reflect.Str(Reflect.Prop(subject, "Name"));
            if (id is not null && name is not null) byId[id] = name;
        }
        return byId;
    }

    /// <summary>ClassInfo.Index → 科目名。ClassInfo 只有 SubjectId，名字得回档案里查。</summary>
    private static Dictionary<int, string> MapSubjects(object? profile, object plan)
    {
        var byId = SubjectIndex(profile);
        var map = new Dictionary<int, string>();
        var classes = Reflect.Items(Reflect.Prop(plan, "Classes"));
        if (classes.Count == 0) return map;

        // Index 是 [JsonIgnore] 的计算列，正常由 ClassIsland 填好；
        // 万一全是 0（老版本或没初始化），退回按顺序配。
        var positional = classes.Count > 1 && classes.All(c => Reflect.Int(Reflect.Prop(c, "Index")) == 0);

        for (var i = 0; i < classes.Count; i++)
        {
            var info = classes[i];
            var idx = positional ? i : Reflect.Int(Reflect.Prop(info, "Index"));
            if (idx < 0) idx = i;

            var subjectId = Reflect.Prop(info, "SubjectId")?.ToString();
            var name = subjectId is not null && byId.TryGetValue(subjectId, out var hit) ? hit : null;
            name ??= SubjectName(info);

            if (!string.IsNullOrWhiteSpace(name)) map[idx] = name!;
        }

        return map;
    }

    /// <summary>没有档案时的兜底：个别版本把科目直接挂在 ClassInfo 上。</summary>
    private static string? SubjectName(object? info)
    {
        foreach (var prop in new[] { "Name", "SubjectName", "Subject", "CourseName", "DisplayName" })
        {
            var v = Reflect.Prop(info, prop);
            if (v is string s && !string.IsNullOrWhiteSpace(s)) return s.Trim();

            if (v is not null && v is not string)
            {
                var nested = Reflect.Str(Reflect.Prop(v, "Name"));
                if (nested is not null) return nested;
            }
        }
        return null;
    }

    /// <summary>档案里第一份「启用着、且有课」的课表。</summary>
    private static object? PickPlan(object? profile)
    {
        var plans = Reflect.Items(Reflect.Prop(profile, "ClassPlans"));
        if (plans.Count == 0) return null;

        foreach (var flag in new[] { "IsActivated", "IsEnabled", "IsActive", "IsCurrent" })
        {
            var hit = plans.FirstOrDefault(p => Reflect.Bool(Reflect.Prop(p, flag)) == true);
            if (hit is not null) return hit;
        }

        // 空课表在 ClassIsland 里很常见（新建没排课的、临时复制的），
        // 挑到它就等于没有课表，所以优先选真带课的那份。
        return plans.FirstOrDefault(p => Reflect.Items(Reflect.Prop(p, "Classes")).Count > 0) ?? plans[0];
    }

    private static object? FindLayout(object? profile, object plan)
    {
        var layouts = Reflect.Items(Reflect.Prop(profile, "TimeLayouts"));
        if (layouts.Count == 0) return null;

        var id = Reflect.Prop(plan, "TimeLayoutId")?.ToString();
        if (!string.IsNullOrWhiteSpace(id))
        {
            foreach (var layout in layouts)
            {
                if (Reflect.Prop(layout, "Id")?.ToString() == id) return layout;
            }
        }

        return layouts[0];
    }
}
