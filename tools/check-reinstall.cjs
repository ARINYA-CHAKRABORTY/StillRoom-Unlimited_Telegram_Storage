// Run from the project root with node tools/check-reinstall.cjs (Node 22.13+).
// No device or network required. Exercise the actual Room schema and DAO queries.
const { DatabaseSync } = require("node:sqlite");
const assert = require("node:assert/strict");
const { createHash } = require("node:crypto");
const { readFileSync } = require("node:fs");
const db = new DatabaseSync(":memory:");
const model = require("../app/schemas/com.pocketalbums.backup.BackupDatabase/8.json").database;
for (const table of model.entities) {
  for (const ddl of [table, ...(table.indices || [])]) {
    db.exec(ddl.createSql.replaceAll("$"+"{TABLE_NAME}", table.tableName));
  }
}
const src = readFileSync("app/src/main/java/com/pocketalbums/backup/Catalog.kt", "utf8");
const queries = new Map([...src.matchAll(/@Query\("""([\s\S]*?)"""\)\s*(?:suspend\s+)?fun\s+(\w+)/g)]
  .map(([, sql, name]) => [name, db.prepare(sql)]));
const find = queries.get("confirmedMedia");
const digest = text => createHash("sha256").update(text).digest("hex");
const hash = digest("photo");
const phone = {hash, size:5, uri:"content://media/new/10", folder:"phone:Camera", filename:"renamed.jpg"};
db.exec("INSERT INTO destination(slot,accountId,chatId,title,nextSendAt,wifiOnly) VALUES (1,7,123,'Backup',0,0)");
db.exec("INSERT INTO albums(key,label,enabled) VALUES ('phone:Camera','Camera',0),('cloud:a','Old',0)");
function media(id, album, status, uri, revision) {
  db.prepare("INSERT INTO media(id,albumKey,albumLabel,filename,mime,size,captureSource,captureOrder,status,attempts,retryAt,sha256,sourceUri,revision) VALUES (?,?, 'Old','original.jpg','image/jpeg',5,'EXIF',1,?,0,0,?,?,?)")
    .run(id,album,status,hash,uri,revision);
}
const copy = db.prepare("INSERT INTO remote_copies(mediaId,chatId,state,messageId) VALUES (?,?,?,?)");
media("saved","cloud:a","SYNCED",null,null);
copy.run("saved",456,"CONFIRMED",70);
assert.equal(find.get(phone),undefined); // mirror-only
copy.run("saved",123,"CHECKING",71);
assert.equal(find.get(phone),undefined);
db.exec("UPDATE remote_copies SET state='CONFIRMED' WHERE chatId=123");
assert.equal(queries.get("backedMediaSizes").get().size,5);
assert.equal(find.get(phone).id,"saved"); // different name, path and date
assert.equal(find.get({...phone,filename:"original.jpg",hash:digest("other")}),undefined);
assert.equal(find.get({...phone,size:6}),undefined);
const link = queries.get("linkRestored");
const data = {id:"saved",previousUri:null,previousRevision:null,hash,folder:phone.folder,label:"Camera",uri:phone.uri,revision:"v1"};
assert.equal(link.run(data).changes,1);
for (const enabled of [1,0,1,0,1]) {
  db.prepare("UPDATE albums SET enabled=? WHERE key='phone:Camera'").run(enabled);
  assert.equal(find.get(phone).id,"saved");
  assert.equal(queries.get("oldest").get(),undefined);
  assert.equal(queries.get("pendingFolders").all().length,0);
}
media("queued",phone.folder,"PENDING",phone.uri,"v2");
assert.equal(queries.get("oldest").get().id,"queued");
assert.equal(find.get(phone).id,"saved"); // worker's staged hash guard
assert.equal(queries.get("removeUnsentDuplicate").run({id:"queued",uri:phone.uri,revision:"v2"}).changes,1);
assert.equal(link.run({...data,previousUri:phone.uri,previousRevision:"v1",revision:"v2"}).changes,1);
assert.equal(queries.get("pendingFolders").all().length,0);
assert.equal(find.get({...phone,uri:"content://media/another/99"}).id,"saved");
media("doc","saf:docs","SYNCED",null,null);
copy.run("doc",123,"CONFIRMED",72);
db.exec("UPDATE remote_copies SET state='MISSING' WHERE mediaId='saved' AND chatId=123");
assert.equal(find.get(phone),undefined); // no false match from documents
assert.equal(link.run({...data,previousUri:phone.uri,previousRevision:"v2",revision:"v3"}).changes,0);
console.log("Passed restore, folder toggles, renamed files, changed revisions, queue cleanup, distinct bytes and primary copy checks.");

