"""Replay the actual v11-to-v12 SQL and inbox queries on synthetic messages."""
import re
import sqlite3
from pathlib import Path

folder = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/smsclassifier/app/data'
db = sqlite3.connect(':memory:')
db.row_factory = sqlite3.Row
db.executescript("""
CREATE TABLE messages(id INTEGER PRIMARY KEY, sender TEXT NOT NULL, body TEXT NOT NULL,
  ts INTEGER, threadId INTEGER, type INTEGER, read INTEGER, isOtp INTEGER, otpIntent TEXT,
  isPhishing INTEGER, phishScore REAL, reviewed INTEGER, userCorrected INTEGER, reasonsJson TEXT, linkVerdictsJson TEXT);
CREATE INDEX index_messages_threadId_ts ON messages(threadId,ts);
CREATE INDEX index_messages_ts ON messages(ts);
""")
db.executemany('INSERT INTO messages VALUES(?,?,?,?,?,1,0,0,null,null,null,0,?,null,null)',
               ((i,'Sender'+str(i%1250),'ordinary',i,i%1250,int(i==1)) for i in range(1,100001)))
before=db.execute('SELECT COUNT(*),SUM(id),SUM(ts),SUM(length(body)) FROM messages').fetchone()
migration=(folder/'AppDatabase.kt').read_text(encoding='utf-8').split('object : Migration(11, 12)')[1].split('private val MIGRATION_1_2')[0]
for stmt in re.findall(r'db.execSQL\("(.+?)"\)',migration):
    db.execute(stmt)
assert tuple(before)==tuple(db.execute('SELECT COUNT(*),SUM(id),SUM(ts),SUM(length(body)) FROM messages').fetchone())
assert db.execute('SELECT otpCorrected AND riskCorrected FROM messages WHERE id=1').fetchone()[0]
dao=(folder/'MessageDao.kt').read_text(encoding='utf-8')
def sql(name):
    value=dao.split('fun '+name+'(')[0].rsplit('@Query(',1)[-1].strip()
    value=value[:value.rfind(')')].strip()
    for constant in ('INBOX_MATCH','INBOX_FOLDER'):
        repl=dao.split('const val '+constant+' = """')[1].split('"""\n\n')[0].split('"""\n')[0]
        value=re.sub(r'"+\s*\+ '+constant+r' \+\s*"+',lambda _:repl,value)
    return value.strip('"')
def query(category,term='',unread=False,name='inboxThreads'):
    return list(db.execute(sql(name),dict(category=category,term=term,unreadOnly=unread)))
db.execute("UPDATE messages SET body='Card bill due 50%_x' WHERE id=42")
db.execute("UPDATE messages SET body='Shop now',starred=1 WHERE id=43")
db.execute("UPDATE messages SET read=1 WHERE id=44")
db.execute("INSERT INTO sender_prefs VALUES('Sender44','PROMOTIONS',1)")
assert len(query('ALL'))==1250
assert query('ALL')[0]['sender']=='Sender44'
assert query('TRANSACTIONS','50%_')[0]['id']==42
assert query('STARRED')[0]['id']==43
assert query('PROMOTIONS','Shop now',True,'inboxPaged')[0]['id']==43
assert len(query('PROMOTIONS','Sender44',True,'inboxPaged'))==79
db.execute("UPDATE messages SET folder='PERSONAL' WHERE id=43")
assert not query('PROMOTIONS','Shop now')
assert query('PERSONAL','Shop now')[0]['id']==43
def classify(i):
    db.execute(sql('saveClassification'),dict(id=i,otp=0,intent=None,phishing=1,score=.97,reasons='[]',links=None))
def decide(i,otp_changed,risk_changed):
    db.execute(sql('saveUserDecision'),dict(id=i,otp=1,intent='PAYMENT_OTP',phishing=0,score=0,
               otpChanged=otp_changed,riskChanged=risk_changed))
def state(i):
    return tuple(db.execute('SELECT isOtp,isPhishing,starred,folder FROM messages WHERE id=?',(i,)).fetchone())
classify(1)
assert state(1)[:2]==(0,None)
decide(43,True,False)
classify(43)
assert state(43)==(1,1,1,'PERSONAL')
decide(43,False,True)
classify(43)
assert state(43)==(1,0,1,'PERSONAL')
for i in range(100001,100051):
    db.execute("INSERT INTO messages(id,sender,body,ts,threadId,type,read,reviewed,userCorrected) VALUES(?,'Burst','same time',0,9000,1,0,0,0)",(i,))
burst=query('ALL','same time')[0]
assert burst['id']==100050 and burst['threadSize']==50
print('OK: v11 upgrade 100000 rows, 1250 threads, literal search, unread, move, pin, star, 3 correction races, 50 equal timestamps')
