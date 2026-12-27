using System.Runtime.InteropServices;
using System.Runtime.InteropServices.Marshalling;
using Windows.Graphics.DirectX.Direct3D11;
using WinRT;

namespace MediaSafe.Media;

/// <summary>
/// Поверхность, на которую плеер Windows кладёт кадр, и чтение этого кадра в обычную память. Картинку потом
/// рисует само окно, поэтому видео ведёт себя как любая другая картинка и на диск нигде не попадает.
/// </summary>
internal sealed unsafe partial class VideoCanvas : IDisposable
{
    private const int Bgra = 87, RenderTarget = 32, Staging = 3, CpuRead = 0x20000, MapRead = 1;

    private readonly nint device;
    private readonly nint context;
    private readonly nint target;
    private readonly nint staging;

    public VideoCanvas(int width, int height)
    {
        (Width, Height) = (width, height);
        const int hardware = 1, software = 5, bgraSupport = 0x20, videoSupport = 0x800, version = 7;
        // Без видеокарты, например в виртуальной машине, рисует сама Windows.
        if (D3D11CreateDevice(0, hardware, 0, bgraSupport | videoSupport, 0, 0, version, out device, 0, out context) < 0)
            Marshal.ThrowExceptionForHR(D3D11CreateDevice(0, software, 0, bgraSupport, 0, 0, version, out device, 0, out context));
        target = Texture(new TextureInfo { Width = width, Height = height, MipLevels = 1, ArraySize = 1, Format = Bgra, Samples = 1, BindFlags = RenderTarget });
        staging = Texture(new TextureInfo { Width = width, Height = height, MipLevels = 1, ArraySize = 1, Format = Bgra, Samples = 1, Usage = Staging, CpuAccess = CpuRead });

        var dxgiSurface = new Guid("cafcb56c-6ac3-4889-bf47-9e23bbd260ec");
        Marshal.ThrowExceptionForHR(Marshal.QueryInterface(target, in dxgiSurface, out var plain));
        try
        {
            Marshal.ThrowExceptionForHR(CreateDirect3D11SurfaceFromDXGISurface(plain, out var inspectable));
            Surface = MarshalInterface<IDirect3DSurface>.FromAbi(inspectable);
            Marshal.Release(inspectable);
        }
        finally
        {
            Marshal.Release(plain);
        }
    }

    public int Width { get; }
    public int Height { get; }

    /// <summary>Сюда плеер рисует кадр.</summary>
    public IDirect3DSurface Surface { get; }

    /// <summary>Переписывает кадр в память окна.</summary>
    public void CopyTo(nint pixels, int stride)
    {
        // ID3D11DeviceContext: 47 — CopyResource, 14 — Map, 15 — Unmap.
        var table = *(nint**)context;
        ((delegate* unmanaged[Stdcall]<nint, nint, nint, void>)table[47])(context, staging, target);
        Mapped mapped;
        Marshal.ThrowExceptionForHR(((delegate* unmanaged[Stdcall]<nint, nint, int, int, int, Mapped*, int>)table[14])(context, staging, 0, MapRead, 0, &mapped));
        try
        {
            for (var row = 0; row < Height; row++) Buffer.MemoryCopy((byte*)mapped.Data + row * mapped.RowPitch, (byte*)pixels + row * stride, stride, Math.Min(stride, mapped.RowPitch));
        }
        finally
        {
            ((delegate* unmanaged[Stdcall]<nint, nint, int, void>)table[15])(context, staging, 0);
        }
    }

    private nint Texture(TextureInfo info)
    {
        // ID3D11Device: 5 — CreateTexture2D.
        nint texture;
        Marshal.ThrowExceptionForHR(((delegate* unmanaged[Stdcall]<nint, TextureInfo*, void*, nint*, int>)(*(nint**)device)[5])(device, &info, null, &texture));
        return texture;
    }

    public void Dispose()
    {
        Surface.Dispose();
        Playback.Release(Surface);
        foreach (var item in new[] { staging, target, context, device })
            if (item != 0) Marshal.Release(item);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct TextureInfo
    {
        public int Width, Height, MipLevels, ArraySize, Format, Samples, Quality, Usage, BindFlags, CpuAccess, Misc;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Mapped
    {
        public nint Data;
        public int RowPitch, DepthPitch;
    }

    [LibraryImport("d3d11")]
    private static partial int D3D11CreateDevice(nint adapter, int driver, nint software, int flags, nint levels, int levelCount, int sdk, out nint device, nint level, out nint context);

    [LibraryImport("d3d11")]
    private static partial int CreateDirect3D11SurfaceFromDXGISurface(nint surface, out nint result);
}
