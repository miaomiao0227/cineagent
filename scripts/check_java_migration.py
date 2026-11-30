import os,sys,json,urllib.request,urllib.error
from pathlib import Path
cfg=dict(line.split('=',1) for line in (Path(sys.argv[1])/'configs/.env').read_text(encoding='utf-8-sig').splitlines() if '=' in line)
def call(base,path,body=None,method=None,token=None):
    headers={'Content-Type':'application/json'}
    if token:headers['Authorization']='Bearer '+token
    req=urllib.request.Request(base+path,data=json.dumps(body).encode() if body is not None else None,method=method,headers=headers)
    try:
        with urllib.request.urlopen(req,timeout=15) as r:return r.status,json.load(r)
    except urllib.error.HTTPError as e:return e.code,json.load(e)
python='http://127.0.0.1:18000'
java=sys.argv[2] if len(sys.argv)>2 else 'http://127.0.0.1:18080'
status,result=call(python,'/api/auth/login',{'email':'demo@cineagent.local','password':cfg['DEMO_PASSWORD']})
assert status==200,'Demo login unavailable'
python_token=result['access_token']
status,result=call(java,'/api/auth/login',{'email':'demo@cineagent.local','password':cfg['DEMO_PASSWORD']})
assert status==200,'Java login failed'
token=result['access_token']
assert call(python,'/api/users/me',token=token)[0]==200
assert call(java,'/api/auth/login',{'email':'demo@cineagent.local','password':'invalid-smoke-password'})[0]==401
assert call(java,'/api/auth/signup',{'email':'invalid','password':'short'})[0]==422
assert call(java,'/api/me/behaviors',token=python_token)[0]==200
assert call(java,'/health')[1]['service']=='cineagent-java'
path='/api/me/movies/318/behavior'
assert call(java,path)[0]==401
assert call(java,path,token=token)==call(python,path,token=token)
assert call(java,path,{'rating':11},'PUT',token)[0]==422
assert call(java,'/api/me/behaviors',token=token)[0]==200
assert call(java,'/api/admin/jobs',token=token)[0]==403
assert call(java,'/api/me/recommendations?limit=3',token=token)[0]==200
assert call(java,'/api/movies/318')[0]==200
print('Java health, JWT, owner read parity, invalid write, library, admin denial and Python bridge passed')


# Synthetic account and scoped cleanup via existing Python container.
import uuid,secrets,subprocess
from concurrent.futures import ThreadPoolExecutor
email='java-smoke-'+uuid.uuid4().hex+'@example.test'
password=secrets.token_urlsafe(24)
try:
    body={'email':email,'password':password,'preferred_genres':['Drama']}
    code,user=call(java,'/api/auth/signup',body)
    assert code==201,('signup',code)
    assert user['is_superuser']==0
    assert call(java,'/api/auth/signup',body)[0]==409
    code,session=call(java,'/api/auth/login',{'email':email,'password':password})
    assert code==200
    fresh=session['access_token']
    assert call(python,'/api/users/me',token=fresh)[0]==200
    rec='/api/me/recommendations?limit=3&q='+uuid.uuid4().hex
    a=call(java,rec,token=fresh)[1]
    b=call(java,rec,token=fresh)[1]
    assert a['cache_status']=='miss' and b['cache_status']=='hit', (a.get('cache_status'),b.get('cache_status'))
    assert [i['movie_id'] for i in a['items']]==[i['movie_id'] for i in b['items']]
    with ThreadPoolExecutor(max_workers=4) as pool:
        updates=list(pool.map(lambda _:call(java,path,{'favorite':True,'seen':True},'PUT',fresh),range(8)))
    assert all(code==200 for code,_ in updates)
    assert len({row['behavior_version'] for _,row in updates})==1
    assert call(python,path,token=fresh)[1]['seen'] is True
    newer=call(java,rec,token=fresh)[1]
    assert newer['cache_status']=='miss' and newer['behavior_version']>b['behavior_version']
    assert all(x['movie_id']!=318 for x in newer['items'])
    print('Java cache miss, hit, behavior version invalidation and watched exclusion passed')
    assert call(java,'/api/ratings',{'movie_id':318,'rating':8},token=fresh)[0]==201
    assert call(java,'/api/ratings/movie/318',method='DELETE',token=fresh)[0]==200
    assert call(java,'/api/ratings/movie/318',token=fresh)[1]['rating'] is None
    print('Java signup, duplicate registration, 8 concurrent idempotent writes and rating mutations passed')
finally:
    docker=Path(os.environ['LOCALAPPDATA'])/'Programs/DockerDesktop/resources/bin/docker.exe'
    code="""import sys
from sqlalchemy import delete,select
from app.database import SessionLocal
from app.models import User
from app.behavior.models import Behavior,BehaviorVersion
with SessionLocal.begin() as db:
    uid=db.scalar(select(User.user_id).where(User.email==sys.argv[1]))
    if uid is not None:
        db.execute(delete(Behavior).where(Behavior.user_id==uid))
        db.execute(delete(BehaviorVersion).where(BehaviorVersion.user_id==uid))
        db.execute(delete(User).where(User.user_id==uid))
"""
    subprocess.run([str(docker),'exec','cineagent-backend-1','python','-c',code,email],check=True)
import time
code,admin=call(java,'/api/auth/login',{'email':'admin@cineagent.local','password':cfg['DEMO_PASSWORD']})
assert code==200,('admin login',code)
admin_token=admin['access_token']
request={'request_id':str(uuid.uuid4()),'movie_ids':[318]}
code,job=call(java,'/api/admin/jobs',request,token=admin_token)
assert code==202,('job creation',code)
assert call(java,'/api/admin/jobs',request,token=admin_token)[1]['id']==job['id']
assert call(java,'/api/admin/jobs',{**request,'movie_ids':[1]},token=admin_token)[0]==409
deadline=time.monotonic()+30
try:
    while time.monotonic()<deadline:
        code,state=call(java,'/api/admin/jobs/'+job['id'],token=admin_token)
        assert code==200
        if state['state'] in ('succeeded','failed'):break
        time.sleep(.5)
    assert state['state']=='succeeded' and state['result']['indexed_count']==1
    print('Java job creation, idempotency, conflict and Python worker result passed')
finally:
    code="""import sys,uuid
from sqlalchemy import delete
from app.database import SessionLocal
from app.jobs.models import Job
with SessionLocal.begin() as db:
    db.execute(delete(Job).where(Job.id==uuid.UUID(sys.argv[1]),Job.request_key==uuid.UUID(sys.argv[2]),Job.state.in_(['succeeded','failed'])))
"""
    subprocess.run([str(docker),'exec','cineagent-backend-1','python','-c',code,job['id'],request['request_id']],check=True)

