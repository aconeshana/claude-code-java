package com.claudecode.core.imagestore;

import com.claudecode.core.imagestore.ImageResizer.PastedDims;
import com.claudecode.core.imagestore.ImageResizer.ResizeResult;
import com.claudecode.core.platform.Platform;
import com.claudecode.core.process.ProcessRunner;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import org.apache.commons.lang3.StringUtils;

/** GDI+ fallback for a standalone Windows executable without a working AWT image codec. */
final class WindowsImageResizer {
    private WindowsImageResizer() {}

    // Only numeric dimensions and the byte budget enter the script. Pass the image via
    // stdin, never as a filename or command-line argument. Leave stdout for base64 only.
    private static final String RESIZE = """
        $ErrorActionPreference = 'Stop'
        Add-Type -AssemblyName System.Drawing
        $inputStream = [IO.MemoryStream]::new([Convert]::FromBase64String([Console]::In.ReadToEnd()))
        $source = [Drawing.Image]::FromStream($inputStream)
        $bitmap = [Drawing.Bitmap]::new(%d, %d)
        $graphics = [Drawing.Graphics]::FromImage($bitmap)
        $output = [IO.MemoryStream]::new()
        $limit = %d
        try {
            $graphics.InterpolationMode = [Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
            $graphics.DrawImage($source, 0, 0, $bitmap.Width, $bitmap.Height)
            if ($source.RawFormat.Guid -ne [Drawing.Imaging.ImageFormat]::Jpeg.Guid) {
                $bitmap.Save($output, [Drawing.Imaging.ImageFormat]::Png)
                if ($output.Length -le $limit) {
                    [Console]::Write([Convert]::ToBase64String($output.ToArray()))
                    return
                }
            }
            $codec = [Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() |
                Where-Object { $_.MimeType -eq 'image/jpeg' }
            $options = [Drawing.Imaging.EncoderParameters]::new(1)
            foreach ($quality in 90, 75, 60, 45, 30, 20, 10, 5, 1) {
                $output.SetLength(0)
                $options.Param[0] = [Drawing.Imaging.EncoderParameter]::new(
                    [Drawing.Imaging.Encoder]::Quality, [long]$quality)
                $bitmap.Save($output, $codec, $options)
                $options.Param[0].Dispose()
                if ($output.Length -le $limit) { break }
            }
            [Console]::Write([Convert]::ToBase64String($output.ToArray()))
        } finally {
            $graphics.Dispose()
            $bitmap.Dispose()
            $source.Dispose()
            $inputStream.Dispose()
            $output.Dispose()
        }
        """;

    static ResizeResult tryResize(byte[] bytes, PastedDims original, int maxBytes) {
        if (!Platform.IS_WINDOWS || original == null) return null;
        String root = System.getenv("SystemRoot");
        if (StringUtils.isBlank(root)) return null;
        Path shell = Path.of(root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        if (!shell.isAbsolute()) return null;
        PastedDims dims = ImageResizer.constrainedDimensions(original);
        String script = String.format(Locale.ROOT, RESIZE, dims.displayWidth(), dims.displayHeight(), maxBytes);
        var result = ProcessRunner.runWithInput(
            List.of(shell.toString(), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", script),
            shell.getParent(), Duration.ofSeconds(15), Base64.getEncoder().encodeToString(bytes));
        if (!result.succeeded()) return null;
        try {
            byte[] output = Base64.getDecoder().decode(result.stdout().strip());
            if (output.length == 0 || output.length > maxBytes) return null;
            return new ResizeResult(output, ImageResizer.detectMediaType(output, "jpeg"), dims);
        } catch (IllegalArgumentException _) {
            return null;
        }
    }
}
