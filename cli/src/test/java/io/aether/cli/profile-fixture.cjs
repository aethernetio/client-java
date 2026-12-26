const sdk = name => require(require("node:path").resolve(process.env.AETHER_SDK_BUILD, name));
const A = sdk("aether_api");
const {ClientStateInMemory} = sdk("aether_client_state");
const {ClientCloud} = sdk("aether_client_cloud_priority");
const {UUID} = sdk("aether_types");
const {applySodium, SodiumCryptoProvider} = sdk("aether_crypto_sodium");
const {randomBytes,createHash} = require('node:crypto');
const {CabinetIdentity} = sdk("aether_cabinet");
async function main() {
  if (process.stdout.isTTY || process.stdin.isTTY) throw new Error("Use the Java test harness");
  await applySodium();
  const input = await new Promise(resolve=>process.stdin.once("data", b=>resolve(JSON.parse(b.toString()))));
  const parent = UUID.fromString(input.root);
  const uid = UUID.fromString(input.uid);
  const state = new ClientStateInMemory(parent, ['tcp://127.0.0.1:46110'], undefined, A.CryptoLib.SODIUM);
  state.setUid(uid);
  state.setAlias(UUID.randomUUID());
  state.setMasterKey(SodiumCryptoProvider.INSTANCE.createSymmetricKey());
  state.setServerDescriptor(new A.ServerDescriptor(21, new A.IPAddressAndPortsList([
      new A.IPAddressAndPorts(new A.IPAddressV4(Uint8Array.of(127,0,0,1)), [new A.CoderAndPort(A.AetherCodec.UDP,46120)])
  ]), []));
  state.setCloud(uid, new ClientCloud(uid,new A.Cloud([21])));
  const bytes = state.save();
  const check = new ClientStateInMemory(bytes);
  if (!check.getUid().equals(uid) || !check.getParentUid().equals(parent)) throw Error();
  const selection = {admin:input.uid, root:input.root, role:"admin", device:"fixture", account:"fixture"};
  const accounts = {session:async()=>selection, issueExport:async(root, uid, recipient, state_sha256)=>({
    root, uid, recipient, parent:root, state_sha256, ticket:randomBytes(32).toString("base64url"),
    kind:"client",format:"aether-client-state-v1",expires_at:Math.floor(Date.now()/1000)+110
  })};
  const session = {getClientApi:()=>({toPromise:async()=>({getParent:()=>({toPromise:async()=>parent})})})};
  const identity = new CabinetIdentity(accounts,selection,session,state,selection.admin);
  const result = await identity.exportToJava(new Uint8Array(Buffer.from(input.public_key,"base64url")));
  process.stdout.write(JSON.stringify({uid:selection.admin,parent:selection.root,state_sha256:createHash("sha256").update(bytes).digest("hex"),
    file:Buffer.from(result.file).toString("base64url"),ticket:result.ticket}));
}
main().catch(()=>{process.exitCode=1;});
