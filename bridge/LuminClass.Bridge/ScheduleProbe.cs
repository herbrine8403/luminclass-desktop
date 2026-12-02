using System.Collections;
using System.Globalization;
using System.Reflection;

namespace LuminClass.Bridge;

/// <summary>
/// 读 ClassIsland 今天这一天的课表。
///
/// 同样是反射：ClassIsland 的课表模型（Profile → ClassPlan → TimeLayout → TimeLayoutItem）
/// 在 2.1.x 里小版本之间改过属性名，编译期绑定会让插件直接加载失败，
/// 反射最差也只是返回空课表，桌面端还能靠上下课状态撑着。
///
/// 返回的 index 是「今天的第几节正课」（从 1 开始），不是 ClassIsland 里带午休的序号。
/// 桌面端只拿它做「是不是换节了」的比较，顺序一致就够。
/// </summary>
public static class ScheduleProbe
{
    public sealed record Lesson(int Index, string Subject, string Start, string End);

    public sealed record Result(string Date, List<Lesson> Lessons, string Note);

    /// <summary>ProfileService 只解析一次：它是宿主单例，扫描上千个类型找它没必要每半小时做一遍。</summary>
    private static object? _profileService;

    public static Result Read()
    {
        var date = DateTime.Now.ToString("yyyy-MM-dd");
        try
        {
            var sp = ProbeHostedService.Provider;
            if (sp is null) return new(date, new(), "provider-null");

            var profileService = _profileService ??= ResolveService(sp, "ProfileService");
            if (profileService is null) return new(date, new(), "profile-service-missing");

            var profile = ReadProp(profileService, "Profile");
            if (profile is null) return new(date, new(), "profile-null");

            var plan = PickPlan(profileService, profile);
            if (plan is null) return new(date, new(), "class-plan-missing");

            var layout = ReadProp(plan, "TimeLayout") ?? FindLayout(profile, plan);
            if (layout is null) return new(date, new(), "time-layout-missing");

            var items = ToList(ReadProp(layout, "Layouts"));
            var classes = ToList(ReadProp(plan, "Classes"));
            if (items.Count == 0) return new(date, new(), "layout-empty");

            // 两种常见结构：
            //   A. Classes 与 Layouts 等长，课间项也占一个位置 → 逐项对齐；
            //   B. Classes 只含正课 → 按非课间项顺序配对。
            var aligned = classes.Count == items.Count;
            var lessons = new List<Lesson>();
            var classIdx = 0;
            var seq = 0;

            foreach (var item in items)
            {
                var type = (ReadProp(item, "TimeType")?.ToString() ?? "").ToLowerInvariant();
                var isBreak = type.Contains("break");

                string subject;
                if (aligned)
                {
                    subject = classIdx < classes.Count ? SubjectOf(classes[classIdx]) : "";
                    classIdx++;
                }
                else
                {
                    subject = isBreak ? "" : (classIdx < classes.Count ? SubjectOf(classes[classIdx++]) : "");
                }

                if (isBreak) continue;

                var start = Clock(ReadProp(item, "StartTime"));
                var end = Clock(ReadProp(item, "EndTime"));
                if (start is null || end is null) continue;
                if (string.IsNullOrWhiteSpace(subject)) continue;

                seq++;
                lessons.Add(new Lesson(seq, subject, start, end));
            }

            return new(date, lessons, lessons.Count == 0 ? "lessons-empty" : "");
        }
        catch (Exception ex)
        {
            return new(date, new(), "error: " + ex.GetType().Name);
        }
    }

    /// <summary>当前启用的课表：SelectedClassPlan → IsEnabled → IsActive → 第一份。</summary>
    private static object? PickPlan(object profileService, object profile)
    {
        var direct = ReadProp(profileService, "SelectedClassPlan")
                     ?? ReadProp(profileService, "CurrentClassPlan")
                     ?? ReadProp(profileService, "TodayClassPlan");
        if (direct is not null) return direct;

        var plans = ToList(ReadProp(profile, "ClassPlans"));
        foreach (var flag in new[] { "IsEnabled", "IsActive", "IsCurrent" })
        {
            var hit = plans.FirstOrDefault(p => ReadProp(p, flag) is bool b && b);
            if (hit is not null) return hit;
        }
        return plans.FirstOrDefault();
    }

    private static object? FindLayout(object profile, object plan)
    {
        var layouts = ToList(ReadProp(profile, "TimeLayouts"));
        var id = ReadProp(plan, "TimeLayoutId")?.ToString();
        if (!string.IsNullOrEmpty(id))
        {
            foreach (var l in layouts)
            {
                if (ReadProp(l, "Id")?.ToString() == id) return l;
            }
        }
        return layouts.FirstOrDefault();
    }

    private static string SubjectOf(object? classInfo)
    {
        if (classInfo is null) return "";
        foreach (var name in new[] { "Name", "SubjectName", "DisplayName", "Subject" })
        {
            var v = ReadProp(classInfo, name);
            if (v is string s && !string.IsNullOrWhiteSpace(s)) return s.Trim();
            if (v is not null && v is not string)
            {
                var nested = ReadProp(v, "Name") as string;
                if (!string.IsNullOrWhiteSpace(nested)) return nested.Trim();
            }
        }
        return "";
    }

    private static string? Clock(object? v) => v switch
    {
        null => null,
        TimeSpan ts => ts.ToString(@"hh\:mm", CultureInfo.InvariantCulture),
        DateTime dt => dt.ToString("HH:mm", CultureInfo.InvariantCulture),
        string s when TimeSpan.TryParse(s, out var parsed) => parsed.ToString(@"hh\:mm", CultureInfo.InvariantCulture),
        string s when s.Length == 5 => s,
        _ => null
    };

    private static List<object?> ToList(object? value)
    {
        if (value is IEnumerable e && value is not string)
        {
            var list = new List<object?>();
            foreach (var item in e) list.Add(item);
            return list;
        }
        return new List<object?>();
    }

    private static object? ResolveService(IServiceProvider sp, string keyword)
    {
        foreach (var asm in SafeAssemblies())
        {
            foreach (var t in SafeTypes(asm))
            {
                if (!t.Name.Contains(keyword, StringComparison.Ordinal)) continue;
                if (t.IsAbstract || t.IsGenericTypeDefinition) continue;
                try
                {
                    var svc = sp.GetService(t);
                    if (svc is not null) return svc;
                }
                catch
                {
                    // 不是可解析的服务，继续找
                }
            }
        }
        return null;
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
}
