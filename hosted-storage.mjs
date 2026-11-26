import { createCipheriv, createDecipheriv, createHash, randomBytes } from 'node:crypto';
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { backup } from 'node:sqlite';

export async function openHostedStorage({connectionString,secret,directory}) {
  if (!secret || secret.length < 24) throw Error('Set PARISH_SNAPSHOT_KEY to a strong random value.');
  const {Pool} = await import('pg');
  const pool = new Pool({connectionString,max:2,connectionTimeoutMillis:8000});
  const key = createHash('sha256').update(secret).digest();
  const dbFile = join(directory,'parish.sqlite');
  const backupFile = join(directory,'latest.sqlite');
  const staging = join(directory,'checkpoint.sqlite');
  let revision = 0;
  let queue = Promise.resolve();
  function seal(data) {
    const nonce = randomBytes(12);
    const cipher = createCipheriv('aes-256-gcm',key,nonce);
    const bytes = Buffer.concat([cipher.update(data),cipher.final()]);
    return Buffer.concat([nonce,cipher.getAuthTag(),bytes]);
  }
  function unseal(data) {
    const decipher = createDecipheriv('aes-256-gcm',key,data.subarray(0,12));
    decipher.setAuthTag(data.subarray(12,28));
    return Buffer.concat([decipher.update(data.subarray(28)),decipher.final()]);
  }
  await pool.query('CREATE TABLE IF NOT EXISTS parish_checkpoint (id INTEGER PRIMARY KEY, revision INTEGER NOT NULL, current_data BYTEA NOT NULL, backup_data BYTEA)');
  const saved = (await pool.query('SELECT * FROM parish_checkpoint WHERE id=1')).rows[0];
  if (saved) {
    revision = saved.revision;
    writeFileSync(dbFile,unseal(saved.current_data));
    if (saved.backup_data) writeFileSync(backupFile,unseal(saved.backup_data));
  }
  return {
    initialized: Boolean(saved),
    ordered(work) {
      const next = queue.then(work);
      queue = next.catch(()=>{});
      return next;
    },
    async save(db,saveBackup = false) {
      await backup(db,staging);
      const current = seal(readFileSync(staging));
      const previous = saveBackup && existsSync(backupFile) ? seal(readFileSync(backupFile)) : null;
      const result = revision === 0
        ? await pool.query('INSERT INTO parish_checkpoint(id, revision, current_data, backup_data) VALUES(1,1,$1,$2) ON CONFLICT DO NOTHING RETURNING revision',[current,previous])
        : await pool.query('UPDATE parish_checkpoint SET revision=revision+1,current_data=$1,backup_data=COALESCE($2,backup_data) WHERE id=1 AND revision=$3 RETURNING revision',[current,previous,revision]);
      if (!result.rowCount) {
        const error = Error('The active demo database changed during a deployment.');
        error.checkpointConflict = true;
        throw error;
      }
      revision = result.rows[0].revision;
    }
  };
}
