"""INT08 admitted observer controls; synthetic receipts are not broker qualification."""
import copy
import unittest
import kafka_observation_boundary as b


def receipt():
    return {'topic':'t','topic_id':'id','isolation':'read_committed','auto_commit':False,
            'atomic_snapshot':False,'claim':'presence','record_count':2,
            'partitions':[{'partition':0,'lower':0,'begin':0,'upper':5,'high_watermark':5,
                           'position':5,'after_begin':0,'after_upper':8,'after_high_watermark':8,'count':2},
                          {'partition':1,'lower':0,'begin':0,'upper':0,'high_watermark':0,
                           'position':0,'after_begin':0,'after_upper':2,'after_high_watermark':2,'count':0}],
            'after_topic_id':'id','after_partitions':[0,1]}


class CommittedRangeTests(unittest.TestCase):
    def validate(self, r=None, records=None):
        r=receipt() if r is None else r
        records=[{'partition':0,'offset':0,'payload':'{"metricId":"m"}'},
                 {'partition':0,'offset':3,'payload':'{"metricId":"m.extra"}'}] if records is None else records
        if not hasattr(b,'prove_completed_range'):
            # Reproduce the actual old completion predicate without changing its negative oracle.
            b.prove_stable_committed_ceiling({p['partition']:p['upper'] for p in r['partitions']},
                                            {p['partition']:p['after_upper'] for p in r['partitions']})
        else: b.prove_completed_range(r,records)
        return records
    def test_advancing_frontier_completed_interval(self): self.validate()
    def test_exact_identity_and_prefix_decoy(self):
        rows=self.validate();self.assertEqual(1,b.count_identity_matches([r['payload'] for r in rows],'m'))
    def test_records_outside_interval_rejected(self):
        with self.assertRaises(b.KafkaObsError):self.validate(records=[{'partition':0,'offset':5,'payload':'{"metricId":"m"}'}])
    def test_empty_intervals(self):
        r=receipt();r['partitions']=r['partitions'][1:];r['partitions'][0]['partition']=0;r['after_partitions']=[0];r['record_count']=0;self.validate(r,[])
    def test_transaction_gaps_preserved(self):self.validate()
    def test_unresolved_relevant_transaction_rejected(self):
        r=receipt();r['claim']='settled';r['partitions'][0]['high_watermark']=6
        with self.assertRaises(b.KafkaObsError):self.validate(r)
    def test_open_transaction_excluded_from_presence_interval(self):
        r=receipt();r['partitions'][1]['high_watermark']=3;r['partitions'][1]['after_high_watermark']=3;self.validate(r)
    def test_changed_inventory_rejected(self):
        for key,value in [('after_partitions',[0]),('after_topic_id','replacement')]:
            with self.subTest(key=key),self.assertRaises(b.KafkaObsError):r=receipt();r[key]=value;self.validate(r)
    def test_retention_and_regression_rejected(self):
        for key,value in [('begin',1),('after_begin',1),('after_upper',4),('after_high_watermark',4),('lower',6)]:
            with self.subTest(key=key),self.assertRaises(b.KafkaObsError):r=receipt();r['partitions'][0][key]=value;self.validate(r)
    def test_partial_consumption_rejected(self):
        r=receipt();r['partitions'][0]['position']=4
        with self.assertRaises(b.KafkaObsError):self.validate(r)
    def test_malformed_records_rejected(self):
        for payload in ['bad','{}','{"metricId":"m","metricId":"decoy"}','{"metricId":"m","value":NaN}']:
            with self.subTest(payload=payload),self.assertRaises(b.KafkaObsError):self.validate(records=[{'partition':0,'offset':0,'payload':payload},{'partition':0,'offset':3,'payload':'{"metricId":"m"}'}])
    def test_incorrect_accounting_rejected(self):
        r=receipt();r['record_count']=3
        with self.assertRaises(b.KafkaObsError):self.validate(r)
    def test_duplicate_or_reversed_offsets_rejected(self):
        for offsets in [(0,0),(3,0)]:
            with self.subTest(offsets=offsets),self.assertRaises(b.KafkaObsError):self.validate(records=[{'partition':0,'offset':i,'payload':'{"metricId":"m"}'} for i in offsets])
    def test_no_auto_commit_or_wrong_isolation(self):
        for key,value in [('auto_commit',True),('isolation','read_uncommitted'),('atomic_snapshot',True)]:
            with self.subTest(key=key),self.assertRaises(b.KafkaObsError):r=receipt();r[key]=value;self.validate(r)
    def test_original_stable_ceiling_remains_inconclusive(self):
        with self.assertRaises(b.KafkaObsError):b.prove_stable_committed_ceiling({0:5},{0:8})
    def test_replay_same_lower_and_bounded_absence(self):
        rows=self.validate();self.assertEqual(0,b.count_identity_matches([r['payload'] for r in rows],'forbidden'))
        r=receipt();r['claim']='settled';r['partitions'][0]['upper']=8;r['partitions'][0]['high_watermark']=8;r['partitions'][0]['position']=8
        self.validate(r,rows)

class ProtocolTests(unittest.TestCase):
    def protocol(self):
        import base64,json
        r=receipt();r.update(kind='complete',mode='observe')
        events=[{'kind':'record','partition':0,'offset':i,'key':'','value':base64.b64encode(p.encode()).decode()} for i,p in [(0,'{"metricId":"m"}'),(3,'{"metricId":"m.extra"}')]]
        return events+[r]
    def test_valid_protocol(self):
        import committed_range_observer as o,json
        r,rows=o.validate_protocol('\n'.join(map(json.dumps,self.protocol())),'observe');self.assertEqual(2,len(rows))
    def test_missing_partial_or_duplicate_completion(self):
        import committed_range_observer as o,json
        e=self.protocol()
        for events in [e[:-1],e+[e[-1]],[]]:
            with self.subTest(events=len(events)),self.assertRaises(b.KafkaObsError):o.validate_protocol('\n'.join(map(json.dumps,events)),'observe')
    def test_duplicate_protocol_field(self):
        import committed_range_observer as o
        with self.assertRaises(b.KafkaObsError):o.validate_protocol('{"kind":"complete","kind":"record"}','observe')
    def test_changed_lower_boundary(self):
        import committed_range_observer as o,json
        lower={'topic':'t','topic_id':'id','partitions':[{'partition':0,'upper':2},{'partition':1,'upper':0}]}
        with self.assertRaisesRegex(b.KafkaObsError,'LOWER_BOUNDARY'):o.validate_protocol('\n'.join(map(json.dumps,self.protocol())),'observe',lower)
    def test_wrong_topic_identity(self):
        import committed_range_observer as o,json
        lower={'topic':'t','topic_id':'replacement','partitions':[]}
        with self.assertRaisesRegex(b.KafkaObsError,'TOPIC_ID'):o.validate_protocol('\n'.join(map(json.dumps,self.protocol())),'observe',lower)
    def test_timeout_never_yields_completion(self):
        import committed_range_observer as o,subprocess,tempfile
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as d,patch.object(o,'install',return_value=('/fixture',{})),patch.object(o.subprocess,'run',side_effect=subprocess.TimeoutExpired(['java'],65)):
            with self.assertRaisesRegex(b.KafkaObsError,'TIMEOUT_INCOMPLETE'):o.observe('agent-e2e-fixture-kafka',evidence=d)
    def test_matrix_bounded_dispatch_preserves_exact_identity(self):
        import sequence_disposition as m,committed_range_observer as o,tempfile
        from unittest.mock import patch
        matrix=object.__new__(m.Matrix);matrix.prefix='agent-e2e-fixture';matrix.evidence='/tmp'
        with patch.dict('os.environ',{'PLATFORM_KAFKA_OBSERVER_CLASSES':'/fixture'}),patch.object(o,'observe',return_value=({},[{'payload':'{"metricId":"m"}'},{'payload':'{"metricId":"m.extra"}'}])) as call:
            self.assertEqual([{'metricId':'m'}],matrix.kafka_metric('m'));self.assertEqual('settled',call.call_args.kwargs['claim'])

if __name__=='__main__':unittest.main(verbosity=2)
