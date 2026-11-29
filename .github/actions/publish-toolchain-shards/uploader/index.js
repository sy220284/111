const fs = require('node:fs')
const path = require('node:path')
const { spawnSync } = require('node:child_process')

const upload = path.join(process.env.GITHUB_WORKSPACE, '.toolchain-upload-action', 'dist', 'upload', 'index.js')
const temporary = fs.mkdtempSync(path.join(process.env.RUNNER_TEMP, 'toolchain-shard-'))
const ids = {}

try {
  for (const component of process.env.TOOLCHAIN_COMPONENTS.trim().split(/\s+/)) {
    if (!/^[a-z-]+$/.test(component)) throw new Error('Invalid toolchain component')
    const folder = path.join(process.env.TOOLCHAIN_BUNDLES, component)
    const manifest = JSON.parse(fs.readFileSync(path.join(folder, 'manifest.json'), 'utf8'))
    if (manifest.component !== component || manifest.schema !== 1 || manifest.parts.length < 1 || manifest.parts.length > 100) {
      throw new Error('Invalid toolchain bundle manifest: ' + component)
    }

    for (const [index, part] of manifest.parts.entries()) {
      const suffix = String(index).padStart(3, '0')
      const file = path.join(folder, 'payload.' + suffix)
      const stat = fs.lstatSync(file)
      if (part.name !== 'payload.' + suffix || !stat.isFile() || stat.size !== part.size ||
          stat.size < 1 || stat.size > 350 * 1024 ** 2) {
        throw new Error('Invalid toolchain bundle part: ' + file)
      }
      const name = '111-toolchain-' + component + '-part-' + suffix
      if (Object.hasOwn(ids, name)) throw new Error('Duplicate toolchain shard: ' + name)
      const output = path.join(temporary, 'output')
      fs.writeFileSync(output, '')
      const result = spawnSync(process.execPath, [upload], {
        stdio: 'inherit',
        env: {
          ...process.env,
          GITHUB_OUTPUT: output,
          INPUT_NAME: name,
          INPUT_PATH: file,
          INPUT_ARCHIVE: 'true',
          INPUT_OVERWRITE: 'false',
          'INPUT_INCLUDE-HIDDEN-FILES': 'false',
          'INPUT_RETENTION-DAYS': '90',
          'INPUT_COMPRESSION-LEVEL': '0',
          'INPUT_IF-NO-FILES-FOUND': 'error',
        },
      })
      if (result.error) throw result.error
      if (result.status !== 0) throw new Error('Upload failed: ' + name)
      const id = fs.readFileSync(output, 'utf8').match(/^artifact-id<<([^\r\n]+)\r?\n([1-9][0-9]*)\r?\n\1\r?$/m)
      if (!id || !Number.isSafeInteger(Number(id[2]))) throw new Error('Invalid artifact ID: ' + name)
      ids[name] = Number(id[2])
    }
  }
  fs.appendFileSync(process.env.GITHUB_OUTPUT, 'ids=' + JSON.stringify(ids) + '\n')
} finally {
  fs.rmSync(temporary, { recursive: true, force: true })
}
