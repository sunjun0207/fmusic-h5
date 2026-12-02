import { InstantiateRuntime, GenerateFP } from './afp.js'

const ready = InstantiateRuntime().then(() => {
  if (window.FMusicHear) window.FMusicHear.onReady()
}).catch((error) => {
  if (window.FMusicHear) window.FMusicHear.onError(0, String((error && error.message) || error))
})

function floatsFrom(b64) {
  const binary = atob(b64)
  const bytes = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i)
  return new Float32Array(bytes.buffer)
}

window.fmusicFingerprint = (job, b64) => {
  ready.then(() => {
    const pcm = floatsFrom(b64)
    const fp = GenerateFP(pcm)
    if (!fp) throw new Error('empty')
    window.FMusicHear.onFingerprint(job, fp)
  }).catch((error) => {
    if (window.FMusicHear) window.FMusicHear.onError(job, String((error && error.message) || error))
  })
}
