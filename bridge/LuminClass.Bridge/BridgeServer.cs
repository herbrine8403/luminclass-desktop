using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace LuminClass.Bridge;

/// <summary>
/// 只监听 127.0.0.1 的极简 HTTP 服务，供 LuminClass 桌面端读取课堂状态。
///
/// 刻意不用 HttpListener：它在 Windows 上需要 URL ACL（普通用户会 AccessDenied），
/// 因此直接用 TcpListener 实现最小 HTTP/1.1。
/// </summary>
public sealed class BridgeServer : IDisposable
{
    public const int Port = 51823;

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase
    };

    private readonly TcpListener _listener = new(IPAddress.Loopback, Port);
    private readonly CancellationTokenSource _cts = new();
    private Task? _loop;

    public void Start()
    {
        _listener.Start();
        _loop = Task.Run(() => AcceptLoopAsync(_cts.Token));
    }

    private async Task AcceptLoopAsync(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await _listener.AcceptTcpClientAsync(token);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (SocketException)
            {
                continue;
            }

            _ = Task.Run(() => HandleAsync(client, token), token);
        }
    }

    private static async Task HandleAsync(TcpClient client, CancellationToken token)
    {
        using (client)
        {
            await using var stream = client.GetStream();
            var buffer = new byte[4096];
            var read = await stream.ReadAsync(buffer, token);
            if (read <= 0) return;

            var request = Encoding.ASCII.GetString(buffer, 0, read);
            var path = request.Split(' ').ElementAtOrDefault(1) ?? "/";

            var (status, body) = Route(path.Split('?')[0]);
            var bodyBytes = Encoding.UTF8.GetBytes(body);
            var header =
                $"HTTP/1.1 {status}\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                $"Content-Length: {bodyBytes.Length}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n";

            await stream.WriteAsync(Encoding.ASCII.GetBytes(header), token);
            await stream.WriteAsync(bodyBytes, token);
        }
    }

    private static (string Status, string Body) Route(string path)
    {
        try
        {
            return path switch
            {
                "/v1/health" => ("200 OK", JsonSerializer.Serialize(new
                {
                    ok = true,
                    plugin = "com.luminclass.bridge",
                    version = "0.2.0",
                    protocol = 1
                }, JsonOptions)),

                "/v1/state" => ("200 OK", JsonSerializer.Serialize(ClassIslandProbe.Read(), JsonOptions)),

                // 课表明细暂不返回：桌面端有兜底课表，状态够驱动开关录
                "/v1/schedule" => ("200 OK", JsonSerializer.Serialize(new
                {
                    date = DateTime.Now.ToString("yyyy-MM-dd"),
                    lessons = Array.Empty<object>()
                }, JsonOptions)),

                // 现场排障入口：把发现到的服务、属性、原始值全部吐出来
                "/v1/dump" => ("200 OK", JsonSerializer.Serialize(ClassIslandProbe.Dump(), JsonOptions)),

                _ => ("404 Not Found", "{\"error\":\"not found\"}")
            };
        }
        catch (Exception ex)
        {
            return ("500 Internal Server Error",
                JsonSerializer.Serialize(new { error = ex.GetType().Name + ": " + ex.Message }, JsonOptions));
        }
    }

    public void Dispose()
    {
        _cts.Cancel();
        _listener.Stop();
        _cts.Dispose();
    }
}
