using System.Collections;
using System.Globalization;
using System.Reflection;
using Microsoft.Extensions.DependencyInjection;

namespace LuminClass.Bridge;

/// <summary>
/// 反射读 ClassIsland 的公共工具。
///
/// 0.2.2 之前踩的坑都在这里：解析服务时把接口跳过了（<c>Type.IsAbstract</c> 对接口
/// 也返回 true），于是只去容器里找 <c>LessonsService</c> 这个实现类——而 ClassIsland
/// 一律按接口注册，实现类根本不在容器里。结果就是「插件在线、端口通、状态全 null」，
/// 桌面端只好退回固定课表。
///
/// 现在按三条路走，前一条命中就不往下走：
///   1. 宿主注册表（Initialize 拿到的 IServiceCollection）里的 ServiceType，精确按名字取；
///   2. 已加载程序集里的同类型（接口优先）；
///   3. 都没有就返回 null，由调用方降级。
/// </summary>
internal static class Reflect
{
    private static readonly Dictionary<string, object> Cache = new(StringComparer.Ordinal);

    /// <summary>按名字找服务（<c>LessonsService</c> / <c>ProfileService</c>…）。</summary>
    public static object? Service(IServiceProvider sp, string keyword)
    {
        lock (Cache)
        {
            if (Cache.TryGetValue(keyword, out var hit)) return hit;
        }

        var found = FindService(sp, keyword);
        if (found is not null)
        {
            lock (Cache) Cache[keyword] = found;
        }
        return found;
    }

    private static object? FindService(IServiceProvider sp, string keyword)
    {
        // 1. 注册表：ServiceType 就是运行时真实身份，不受插件加载上下文影响
        var descriptors = ProbeHostedService.HostServices;
        if (descriptors is not null)
        {
            // 先找名字完全一致的（ILessonsService），再找名字里含关键字的（LessonsService）
            foreach (var exact in new[] { true, false })
            {
                foreach (var d in descriptors)
                {
                    var name = d.ServiceType.Name;
                    var match = exact
                        ? name.Equals(keyword, StringComparison.Ordinal)
                        : name.Contains(keyword, StringComparison.Ordinal);
                    if (!match) continue;
                    var svc = TryGet(sp, d.ServiceType);
                    if (svc is not null) return svc;
                }
            }
        }

        // 2. 兜底：扫已加载的 ClassIsland 程序集，接口优先
        foreach (var type in CandidateTypes(keyword))
        {
            var svc = TryGet(sp, type);
            if (svc is not null) return svc;
        }
        return null;
    }

    private static IEnumerable<Type> CandidateTypes(string keyword)
    {
        var interfaces = new List<Type>();
        var classes = new List<Type>();

        foreach (var asm in AppDomain.CurrentDomain.GetAssemblies())
        {
            var asmName = asm.GetName().Name ?? "";
            if (!asmName.StartsWith("ClassIsland", StringComparison.Ordinal)) continue;

            foreach (var t in SafeTypes(asm))
            {
                if (!t.Name.Contains(keyword, StringComparison.Ordinal)) continue;
                if (t.IsGenericTypeDefinition) continue;
                if (t.IsInterface) interfaces.Add(t);
                else if (!t.IsAbstract) classes.Add(t);
            }
        }

        return interfaces.Concat(classes);
    }

    private static object? TryGet(IServiceProvider sp, Type type)
    {
        try
        {
            return sp.GetService(type);
        }
        catch
        {
            return null;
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

    /// <summary>按顺序试多个属性名，取第一个不为 null 的。字段也认（有些版本是 public 字段）。</summary>
    public static object? Prop(object? target, params string[] names)
    {
        if (target is null) return null;
        var type = target.GetType();

        foreach (var name in names)
        {
            try
            {
                var p = type.GetProperty(name, BindingFlags.Public | BindingFlags.Instance | BindingFlags.FlattenHierarchy);
                if (p is not null && p.GetIndexParameters().Length == 0) return p.GetValue(target);

                var f = type.GetField(name, BindingFlags.Public | BindingFlags.Instance | BindingFlags.FlattenHierarchy);
                if (f is not null) return f.GetValue(target);
            }
            catch
            {
                // 单个属性抛异常（多为懒加载失败）不影响继续试下一个名字
            }
        }
        return null;
    }

    /// <summary>调无 ref/out 参数的同名方法，参数个数对得上就调。</summary>
    public static object? Call(object? target, string name, params object?[] args)
    {
        if (target is null) return null;
        try
        {
            foreach (var m in target.GetType().GetMethods(BindingFlags.Public | BindingFlags.Instance))
            {
                if (m.Name != name) continue;
                var ps = m.GetParameters();
                if (ps.Length != args.Length) continue;
                if (ps.Any(p => p.ParameterType.IsByRef || p.IsOut)) continue;
                return m.Invoke(target, args);
            }
        }
        catch
        {
            // 调用失败按「没有这个方法」处理
        }
        return null;
    }

    /// <summary>
    /// 把集合摊平。
    ///
    /// 关键点：ClassIsland 的 ClassPlans / TimeLayouts / Subjects 是
    /// <c>ObservableDictionary&lt;Guid, T&gt;</c>，直接 foreach 得到的是 KeyValuePair，
    /// 以前把 KeyValuePair 当 ClassPlan 读属性，自然全是 null。
    /// </summary>
    public static List<object?> Items(object? value)
    {
        var list = new List<object?>();
        if (value is null || value is string) return list;

        if (value is IEnumerable)
        {
            foreach (var (_, item) in Pairs(value)) list.Add(item);
            return list;
        }

        // 不实现 IEnumerable 的容器：退一步看 Values
        if (Prop(value, "Values") is IEnumerable values)
        {
            foreach (var item in values) list.Add(item);
        }
        return list;
    }

    /// <summary>集合的键值对视图，字典和普通集合都能用（普通集合的 Key 为 null）。</summary>
    public static IEnumerable<(object? Key, object? Value)> Pairs(object? value)
    {
        if (value is null || value is string) yield break;

        if (value is IDictionary dict)
        {
            foreach (DictionaryEntry e in dict) yield return (e.Key, e.Value);
            yield break;
        }

        if (value is not IEnumerable seq) yield break;

        foreach (var item in seq)
        {
            if (item is null) continue;
            var t = item.GetType();
            if (t.IsGenericType && t.GetGenericTypeDefinition() == typeof(KeyValuePair<,>))
            {
                yield return (Prop(item, "Key"), Prop(item, "Value"));
            }
            else
            {
                yield return (null, item);
            }
        }
    }

    public static string? Str(object? v) => v switch
    {
        null => null,
        string s => string.IsNullOrWhiteSpace(s) ? null : s.Trim(),
        Enum e => e.ToString(),
        _ => null
    };

    public static int Int(object? v)
    {
        switch (v)
        {
            case null: return 0;
            case int i: return i;
            case long l: return (int)l;
            case short s: return s;
            case byte b: return b;
            case Enum e: return Convert.ToInt32(e, CultureInfo.InvariantCulture);
            case string str when int.TryParse(str, out var parsed): return parsed;
            case string: return 0;
            default:
                try { return Convert.ToInt32(v, CultureInfo.InvariantCulture); }
                catch { return 0; }
        }
    }

    public static bool? Bool(object? v) => v switch
    {
        bool b => b,
        string s when bool.TryParse(s, out var parsed) => parsed,
        _ => null
    };

    /// <summary>时间统一转 HH:mm。ClassIsland 2.x 的 TimeLayoutItem 用 TimeSpan。</summary>
    public static string? Clock(object? v)
    {
        switch (v)
        {
            case null:
                return null;
            case TimeSpan ts:
                return ts.ToString(@"hh\:mm", CultureInfo.InvariantCulture);
            case DateTime dt:
                return dt.ToString("HH:mm", CultureInfo.InvariantCulture);
            case string s:
                if (TimeSpan.TryParse(s, CultureInfo.InvariantCulture, out var parsed))
                    return parsed.ToString(@"hh\:mm", CultureInfo.InvariantCulture);
                if (DateTime.TryParse(s, CultureInfo.InvariantCulture, DateTimeStyles.None, out var dtv))
                    return dtv.ToString("HH:mm", CultureInfo.InvariantCulture);
                return null;
            default:
                return null;
        }
    }

    /// <summary>
    /// 时间点是不是「正课」。
    ///
    /// ClassIsland 2.x 的 <c>TimeLayoutItem.TimeType</c> 是 int：0 上课 / 1 课间 /
    /// 2 分割线 / 3 行动。旧版本是枚举（Class / Break）。两种都要认，
    /// 认不出来返回 null（调用方按「正课」处理，宁可多一节也不要错位）。
    /// </summary>
    public static bool? IsLessonType(object? item)
    {
        var raw = Prop(item, "TimeType");
        if (raw is null) return null;

        if (raw is int n) return n == 0;
        if (raw is Enum e) raw = e.ToString();

        var text = (raw.ToString() ?? "").Trim().ToLowerInvariant();
        if (text.Length == 0) return null;
        if (int.TryParse(text, out var num)) return num == 0;

        if (text.Contains("class") || text.Contains("course") || text.Contains("study")) return true;
        if (text.Contains("break") || text.Contains("rest") || text.Contains("recess")
            || text.Contains("divid") || text.Contains("action") || text.Contains("line"))
            return false;
        return null;
    }
}
