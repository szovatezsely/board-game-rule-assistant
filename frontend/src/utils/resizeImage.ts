/**
 * Shrinks a rulebook photo in the browser before it is uploaded.
 *
 * Phone photos are 8–12 MP and several megabytes each, while the server
 * accepts only a few megabytes per request and the vision model reads rulebook
 * text perfectly well at 1600 px on the long edge. Shrinking here, exactly as
 * the server would, means each page is a few hundred kilobytes and a whole
 * rulebook uploads quickly even on a phone connection.
 *
 * The EXIF orientation is applied (a page handed to the model sideways
 * transcribes badly), and the result carries no EXIF of its own.
 */

/** Long edge sent to the vision model; matches the server's INGESTION_MAX_IMAGE_EDGE. */
export const MAX_EDGE = 1600
const JPEG_QUALITY = 0.8

async function decode(file: File): Promise<ImageBitmap> {
  try {
    return await createImageBitmap(file, { imageOrientation: 'from-image' })
  } catch {
    // Older Safari rejects the options bag; it applies EXIF orientation anyway.
    return await createImageBitmap(file)
  }
}

function toBlob(canvas: HTMLCanvasElement): Promise<Blob> {
  return new Promise((resolve, reject) => {
    canvas.toBlob(
      (blob) => (blob ? resolve(blob) : reject(new Error('encode failed'))),
      'image/jpeg',
      JPEG_QUALITY,
    )
  })
}

/** Returns the page as a JPEG no larger than [MAX_EDGE] px on its long edge. */
export async function resizeForUpload(file: File): Promise<Blob> {
  const bitmap = await decode(file)
  try {
    // Never upscale: a larger, blurrier image only costs more vision tokens.
    const scale = Math.min(1, MAX_EDGE / Math.max(bitmap.width, bitmap.height))
    const width = Math.round(bitmap.width * scale)
    const height = Math.round(bitmap.height * scale)

    const canvas = document.createElement('canvas')
    canvas.width = width
    canvas.height = height
    const context = canvas.getContext('2d')
    if (!context) throw new Error('no 2d context')
    // A transparent PNG would otherwise turn black in the JPEG.
    context.fillStyle = '#ffffff'
    context.fillRect(0, 0, width, height)
    context.imageSmoothingQuality = 'high'
    context.drawImage(bitmap, 0, 0, width, height)
    return await toBlob(canvas)
  } finally {
    bitmap.close()
  }
}
