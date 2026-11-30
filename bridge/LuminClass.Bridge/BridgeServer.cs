using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace LuminClass.Bridge;

/// <summary>
/// 只监听 127.0.0.1 的极简 HTTP 服务，供 LuminClass 桌面端读取课表与课堂状态。
/// 刻意不用 HttpListener：它在 Windows 上需要 URL ACL（普通用户会 AccessDenied），
/// 因此这里直接用 TcpListener 实现最小 HTTP/1.1。
/// </summary>
public sealed class BridgeServer : IDisposable
{
    public const int Port = 51823;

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
            if (read <= 0)
            {
                return;
            }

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

    private static (string Status, string Body) Route(string path) => path switch
    {
        "/v1/health" => ("200 OK", JsonSerializer.Serialize(new
        {
            ok = true,
            plugin = "com.luminclass.bridge",
            version = "0.1.0",
            protocol = 1
        })),

        // M1 接入 ClassIsland 的课表服务后填充真实数据
        "/v1/schedule" => ("200 OK", JsonSerializer.Serialize(new
        {
            date = DateTime.Now.ToString("yyyy-MM-dd"),
            lessons = Array.Empty<object>()
        })),

        // M1 接入上下课状态
        "/v1/state" => ("200 OK", JsonSerializer.Serialize(new
        {
            phase = "unknown",
            subject = (string?)null,
            lessonIndex = 0,
            remainingSeconds = 0
        })),

        _ => ("404 Not Found", "{\"error\":\"not found\"}")
    };

    public void Dispose()
    {
        _cts.Cancel();
        _listener.Stop();
        _cts.Dispose();
    }
}
