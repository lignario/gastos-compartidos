import {readFileSync} from 'node:fs';
import assert from 'node:assert/strict';
import {test, before, after, beforeEach} from 'node:test';
import {initializeTestEnvironment, assertFails, assertSucceeds} from '@firebase/rules-unit-testing';
import {doc, collection, setDoc, getDoc, getDocs, updateDoc, deleteDoc, deleteField, query, where, writeBatch, arrayUnion, serverTimestamp} from 'firebase/firestore';
let env;
const code = 'ABCDEFGHJKLM';
const seed = {name:'Trip', inviteCode:code, memberNames:{a:'Alice', guest:'Guest'}, memberClaims:{a:'alice'}, memberIds:['alice'], creatorUid:'alice', defaultCurrency:'UYU'};
const db = uid => uid ? env.authenticatedContext(uid).firestore() : env.unauthenticatedContext().firestore();
before(async () => {env=await initializeTestEnvironment({projectId:'demo-gastos', firestore:{host:'127.0.0.1', port:8185, rules:readFileSync('firestore.rules','utf8')}});});
after(async()=>{await env.cleanup();});
beforeEach(async()=>{await env.clearFirestore(); await env.withSecurityRulesDisabled(async ctx=>{
  const f=ctx.firestore(); await setDoc(doc(f,'groups/g'),seed);
  await setDoc(doc(f,`invitations/${code}`),{groupId:'g'});
  for (const uid of ['alice','bob','carol']) await setDoc(doc(f,`users/${uid}`),{name:uid, communityRulesVersion:'1'});
  await setDoc(doc(f,'groups/g/entries/e'),{amount:10});
});});
const access = async uid => assertSucceeds(setDoc(doc(db(uid),`users/${uid}/groupAccess/g`),{code}));
const claim = (uid,id='guest') => ({[`memberClaims.${id}`]:uid, memberIds:arrayUnion(uid), lastJoinedMemberId:id});
test('unauthenticated access denied',async()=>{
  await assertFails(getDoc(doc(db(),'groups/g')));
  await assertFails(getDoc(doc(db(),`invitations/${code}`)));
});
test('profiles are private',async()=>{
  await assertSucceeds(getDoc(doc(db('alice'),'users/alice')));
  await assertFails(getDoc(doc(db('bob'),'users/alice')));
  await assertFails(getDocs(collection(db('bob'),'users')));
});
test('outsider cannot list or read groups or expenses',async()=>{
  for(const path of ['groups/g','groups/g/entries/e']) await assertFails(getDoc(doc(db('bob'),path)));
  await assertFails(getDocs(collection(db('bob'),'groups')));
});
test('member query and existing content still work',async()=>{
  await assertSucceeds(getDocs(query(collection(db('alice'),'groups'),where('memberIds','array-contains','alice'))));
  await assertSucceeds(getDoc(doc(db('alice'),'groups/g/entries/e')));
  await assertSucceeds(updateDoc(doc(db('alice'),'groups/g'),{name:'Renamed', 'memberNames.new':'New guest'}));
  for(const sub of ['entries','notes','tasks']) await assertSucceeds(setDoc(doc(db('alice'),`groups/g/${sub}/new`),{text:'test'}));
});
test('only creator can remove one unclaimed person without changing other fields',async()=>{
  await assertSucceeds(updateDoc(doc(db('alice'),'groups/g'),{'memberNames.guest':deleteField()}));
  const group = await getDoc(doc(db('alice'),'groups/g'));
  if ('guest' in group.data().memberNames) throw new Error('Guest was not removed');
  if (group.data().memberNames.a !== 'Alice') throw new Error('Claimed person changed');
});
test('creator can remove an unused guest from a legacy group without memberClaims',async()=>{
  await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),'groups/g'),{
    name:'Legacy', inviteCode:code, memberNames:{a:'Alice',guest:'Guest'}, memberIds:['alice']
  }));
  await assertSucceeds(updateDoc(doc(db('alice'),'groups/g'),{'memberNames.guest':deleteField()}));
});
test('member removal cannot remove claimed people or combine changes',async()=>{
  await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),'groups/g'),{
    ...seed, memberNames:{...seed.memberNames, guest2:'Second guest'}
  }));
  const ref = doc(db('alice'),'groups/g');
  await assertFails(updateDoc(ref,{'memberNames.a':deleteField()}));
  await assertFails(updateDoc(ref,{'memberNames.guest':deleteField(),'memberNames.guest2':deleteField()}));
  await assertFails(updateDoc(ref,{'memberNames.guest':deleteField(),'memberNames.a':'Changed'}));
});
test('non-creator and blocked guest removal are denied',async()=>{
  await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),'groups/g'),{
    ...seed, memberIds:['alice','bob'], memberClaims:{...seed.memberClaims,b:'bob'},
    memberNames:{...seed.memberNames,b:'Bob'}
  }));
  await assertFails(updateDoc(doc(db('bob'),'groups/g'),{'memberNames.guest':deleteField()}));
  await env.withSecurityRulesDisabled(ctx=>updateDoc(doc(ctx.firestore(),'groups/g'),{blockedMemberIds:['guest']}));
  await assertFails(updateDoc(doc(db('alice'),'groups/g'),{'memberNames.guest':deleteField()}));
});
test('invitation exact lookup allowed but enumeration denied',async()=>{
  await assertSucceeds(getDoc(doc(db('bob'),`invitations/${code}`)));
  await assertFails(getDocs(collection(db('bob'),'invitations')));
});
test('wrong code and grants for other accounts denied',async()=>{
  await assertFails(setDoc(doc(db('bob'),'users/bob/groupAccess/g'),{code:'WRONGCODEABC'}));
  await assertFails(setDoc(doc(db('bob'),'users/alice/groupAccess/g'),{code}));
});
test('valid code allows preview but not expenses until joining',async()=>{
  await access('bob');
  await assertSucceeds(getDoc(doc(db('bob'),'groups/g')));
  await assertFails(getDoc(doc(db('bob'),'groups/g/entries/e')));
});
test('claim guest grants membership and preserves existing expenses',async()=>{
  await access('bob'); await assertSucceeds(updateDoc(doc(db('bob'),'groups/g'),claim('bob')));
  await assertSucceeds(getDoc(doc(db('bob'),'groups/g/entries/e')));
});
test('joining as a new person works',async()=>{
  await access('bob'); await assertSucceeds(updateDoc(doc(db('bob'),'groups/g'),{...claim('bob','b'),'memberNames.b':'Bob'}));
});
test('joining without proof of invitation denied',async()=>{
  await assertFails(updateDoc(doc(db('bob'),'groups/g'),claim('bob')));
});
test('identity theft and double claims denied',async()=>{
  await access('bob'); await assertFails(updateDoc(doc(db('bob'),'groups/g'),claim('bob','a')));
  await assertSucceeds(updateDoc(doc(db('bob'),'groups/g'),claim('bob')));
  await access('carol'); await assertFails(updateDoc(doc(db('carol'),'groups/g'),claim('carol')));
});
test('join cannot alter group, other identities or add another account',async()=>{
  await access('bob');
  for(const extra of [{name:'Hacked'}, {'memberNames.a':'Hacked'}, {'memberClaims.a':'bob'}, {memberIds:['alice','bob','carol']}, {'memberNames.guest':'Hacked'}]) {
    await assertFails(updateDoc(doc(db('bob'),'groups/g'),{...claim('bob'),...extra}));
  }
});
test('members cannot inject new account claims',async()=>{
  await assertFails(updateDoc(doc(db('alice'),'groups/g'),{'memberClaims.guest':'carol',memberIds:arrayUnion('carol')}));
});
test('group creation and invitation are atomic',async()=>{
  const f=db('bob'), data={...seed,memberIds:['bob'],creatorUid:'bob',memberClaims:{b:'bob'},memberNames:{b:'Bob'},inviteCode:'NPQRSTUVWXYZ'};
  await assertFails(setDoc(doc(f,'groups/new'),data));
  const batch=writeBatch(f);batch.set(doc(f,'groups/new'),data);batch.set(doc(f,'invitations/NPQRSTUVWXYZ'),{groupId:'new'});
  await assertSucceeds(batch.commit());
});
test('existing invitation cannot be hijacked',async()=>{
  const f=db('bob'), batch=writeBatch(f);
  batch.set(doc(f,'groups/hijack'),{...seed,memberIds:['bob'],memberClaims:{b:'bob'},memberNames:{b:'Bob'}});
  batch.set(doc(f,`invitations/${code}`),{groupId:'hijack'});
  await assertFails(batch.commit());
});
test('legacy members can still write ordinary shared content during migration',async()=>{
  await env.withSecurityRulesDisabled(async ctx=>{
    const f=ctx.firestore();
    await setDoc(doc(f,'groups/g'),{...seed,memberIds:['alice','dave'],memberClaims:{a:'alice',d:'dave'},memberNames:{a:'Alice',d:'Dave'}});
    await setDoc(doc(f,'users/dave'),{name:'Dave'});
  });
  for(const sub of ['entries','notes','tasks']) {
    const ref=doc(db('dave'),`groups/g/${sub}/legacy`);
    await assertSucceeds(setDoc(ref,{title:'Existing client content'}));
    await assertSucceeds(updateDoc(ref,{title:'Edited by existing client'}));
    await assertSucceeds(deleteDoc(ref));
  }
  await assertFails(setDoc(doc(db('bob'),'groups/g/notes/outsider'),{title:'Denied'}));
});
test('new reporting and moderation still require community acceptance',async()=>{
  await env.withSecurityRulesDisabled(async ctx=>{
    const f=ctx.firestore();
    await setDoc(doc(f,'groups/g'),{...seed,memberIds:['alice','dave'],memberClaims:{a:'alice',d:'dave'},memberNames:{a:'Alice',d:'Dave'}});
    await setDoc(doc(f,'users/dave'),{name:'Dave'});
    await setDoc(doc(f,'users/alice'),{name:'Alice'});
  });
  const report={reporterMemberId:'d',targetCollection:'entries',targetId:'e',targetMemberId:'',targetLabel:'Dinner',reason:'INAPPROPRIATE',details:'Please review.',status:'OPEN',resolution:'',createdAt:serverTimestamp(),resolvedAt:null};
  await assertFails(setDoc(doc(db('dave'),'groups/g/reports/r1'),report));
  await assertFails(updateDoc(doc(db('alice'),'groups/g/entries/e'),{moderationHidden:true,moderatedBy:'alice',moderatedAt:serverTimestamp()}));
  await assertSucceeds(updateDoc(doc(db('alice'),'groups/g/entries/e'),{amount:11}));
  await assertSucceeds(setDoc(doc(db('dave'),'users/dave'),{communityRulesVersion:'1'},{merge:true}));
  await assertSucceeds(setDoc(doc(db('alice'),'users/alice'),{communityRulesVersion:'1'},{merge:true}));
  await assertSucceeds(setDoc(doc(db('dave'),'groups/g/reports/r1'),report));
  await assertSucceeds(updateDoc(doc(db('alice'),'groups/g/entries/e'),{moderationHidden:true,moderatedBy:'alice',moderatedAt:serverTimestamp()}));
});
test('members can report content but only the creator can read and resolve reports',async()=>{
  await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),'groups/g'),{
    ...seed, memberIds:['alice','bob'], memberClaims:{a:'alice',b:'bob'}, memberNames:{a:'Alice',b:'Bob'}
  }));
  const report={reporterMemberId:'b',targetCollection:'entries',targetId:'e',targetMemberId:'',targetLabel:'Dinner',reason:'INAPPROPRIATE',details:'Please review this description.',status:'OPEN',resolution:'',createdAt:serverTimestamp(),resolvedAt:null};
  await assertSucceeds(setDoc(doc(db('bob'),'groups/g/reports/r1'),report));
  await assertFails(getDoc(doc(db('bob'),'groups/g/reports/r1')));
  await assertSucceeds(getDoc(doc(db('alice'),'groups/g/reports/r1')));
  await assertFails(updateDoc(doc(db('bob'),'groups/g/reports/r1'),{status:'DISMISSED',resolution:'DISMISSED',resolvedAt:serverTimestamp()}));
  await assertSucceeds(updateDoc(doc(db('alice'),'groups/g/reports/r1'),{status:'DISMISSED',resolution:'DISMISSED',resolvedAt:serverTimestamp()}));
});
test('only the creator can delete reports while deleting a group',async()=>{
  await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),'groups/g'),{
    ...seed, memberIds:['alice','bob'], memberClaims:{a:'alice',b:'bob'}, memberNames:{a:'Alice',b:'Bob'}
  }));
  const report={reporterMemberId:'b',targetCollection:'entries',targetId:'e',targetMemberId:'',targetLabel:'Dinner',reason:'INAPPROPRIATE',details:'Please review.',status:'OPEN',resolution:'',createdAt:serverTimestamp(),resolvedAt:null};
  await assertSucceeds(setDoc(doc(db('bob'),'groups/g/reports/r1'),report));
  await assertFails(deleteDoc(doc(db('bob'),'groups/g/reports/r1')));
  await assertSucceeds(deleteDoc(doc(db('alice'),'groups/g/reports/r1')));
  await assertSucceeds(deleteDoc(doc(db('alice'),'groups/g')));
});
test('only the creator can hide text or block and restore a member',async()=>{
  await env.withSecurityRulesDisabled(ctx=>setDoc(doc(ctx.firestore(),'groups/g'),{
    ...seed, memberIds:['alice','bob'], memberClaims:{a:'alice',b:'bob'}, memberNames:{a:'Alice',b:'Bob'}
  }));
  await assertFails(updateDoc(doc(db('bob'),'groups/g/entries/e'),{moderationHidden:true}));
  await assertSucceeds(updateDoc(doc(db('alice'),'groups/g/entries/e'),{moderationHidden:true,moderatedBy:'alice',moderatedAt:serverTimestamp()}));
  await assertSucceeds(updateDoc(doc(db('alice'),'groups/g'),{memberIds:['alice'],blockedUserIds:['bob'],blockedMemberIds:['b']}));
  await assertFails(getDoc(doc(db('bob'),'groups/g')));
  await assertFails(access('bob'));
  await assertSucceeds(updateDoc(doc(db('alice'),'groups/g'),{memberIds:['alice','bob'],blockedUserIds:[],blockedMemberIds:[]}));
  await assertSucceeds(getDoc(doc(db('bob'),'groups/g')));
});
test('member can delete own group content, outsider cannot',async()=>{
  await assertFails(deleteDoc(doc(db('bob'),'groups/g/entries/e')));
  await assertSucceeds(deleteDoc(doc(db('alice'),'groups/g/entries/e')));
  await assertSucceeds(deleteDoc(doc(db('alice'),'groups/g')));
});
test('a member can undo a deletion by restoring the same document and fields',async()=>{
  for(const [sub,id,data] of [
    ['entries','payment',{type:'PAYMENT',amount:120,currency:'UYU',paidBy:'a',paidTo:'guest',createdAt:serverTimestamp()}],
    ['tasks','activity',{title:'Clean',memberId:'a',recurDays:7,nextDue:null}],
    ['notes','note',{title:'Plan',content:'Shared text',createdBy:'a'}],
  ]) {
    const ref=doc(db('alice'),`groups/g/${sub}/${id}`);
    await assertSucceeds(setDoc(ref,data));
    const original=(await getDoc(ref)).data();
    await assertSucceeds(deleteDoc(ref));
    await assertSucceeds(setDoc(ref,original));
    assert.deepEqual((await getDoc(ref)).data(),original);
    await assertFails(setDoc(doc(db('bob'),`groups/g/${sub}/${id}`),original));
  }
});
test('rotating the code revokes previously granted preview',async()=>{
  await access('bob');
  await env.withSecurityRulesDisabled(ctx=>updateDoc(doc(ctx.firestore(),'groups/g'),{inviteCode:'NPQRSTUVWXYZ'}));
  await assertFails(getDoc(doc(db('bob'),'groups/g')));
});
