using System.Collections.Concurrent;
using System.Reflection;

namespace LuminClass.Bridge;

/// <summary>
/// 用反射读 ClassIsland 的课堂状态。
///
/// 为什么不直接调 <c>ILessonsService</c>：我们没法在开发机上装 ClassIsland，
/// 也就没法对着每个 2.1.x 小版本验证编译期 API。反射虽然啰嗦，但插件在任何
/// 2.1.x 上都能装上、都能跑，读不到属性时降级为 unknown，而不是「加载失败」。
/// 每个属性名都留了多个候选，配合 /v1/dump 可以按真实版本快速校正。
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
        string? Source);

    private static readonly ConcurrentDictionary<string, object?> Cache = new();
    private static readonly string[] SubjectProps = { "CurrentSubject", "Subject", "CurrentSubjectName", "SubjectName" };
    private static readonly string[] IndexProps = { "CurrentLessonIndex", "LessonIndex", "CurrentIndex" };
    private static readonly string[] RemainingProps = { "RemainingSeconds", "RemainingTime", "Remaining" };

    public static LessonState Read()
    {
        try
        {
            var sp = ProbeHostedService.Provider;
            if (sp is null) return Unknown("provider-null");

            var lessons = ResolveService(sp, "LessonsService");
            if (lessons is null) return Unknown("lessons-service-missing");

            var state = ReadProp(lessons, "CurrentState") ?? lessons;

            var subjectObj = SubjectProps
                .Select(p => ReadProp(state, p) ?? ReadProp(lessons, p))
                .FirstOrDefault(v => v is not null);
            var subject = AsSubjectName(subjectObj);

            var indexObj = IndexProps.Select(p => ReadProp(lessons, p) ?? ReadProp(state, p))
                .FirstOrDefault(v => v is int or string);
            var index = ToInt(indexObj);

            if (index <= 0)
            {
                var item = ReadProp(state, "CurrentTimeLayoutItem") ?? ReadProp(lessons, "CurrentTimeLayoutItem");
                index = ToInt(ReadProp(item, "Index"));
            }

            var remaining = 0;
            foreach (var p in RemainingProps)
            {
                var v = ReadProp(lessons, p) ?? ReadProp(state, p);
                if (v is null) continue;
                remaining = v switch
                {
                    int i => i,
                    TimeSpan ts => (int)ts.TotalSeconds,
                    _ => ToInt(v)
                };
                if (remaining > 0) break;
            }

            string? start = null, end = null;
            var item2 = ReadProp(state, "CurrentTimeLayoutItem") ?? ReadProp(lessons, "CurrentTimeLayoutItem");
            if (item2 is not null)
            {
                start = TimeOf(item2, "StartTime");
                end = TimeOf(item2, "EndTime");
            }

            var phase = !string.IsNullOrWhiteSpace(subject) ? "lesson" : "break";
            if (ReadProp(state, "IsLessonActive") is bool active && !active) phase = "break";

            return new LessonState(phase, subject, index, Math.Max(0, remaining), start, end,
                lessons.GetType().FullName);
        }
        catch (Exception ex)
        {
            return Unknown("error: " + ex.GetType().Name);
        }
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
            current = Read()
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
        new("unknown", null, 0, 0, null, null, reason);
}
