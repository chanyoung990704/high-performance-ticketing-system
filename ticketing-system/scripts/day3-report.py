"""Aggregate a complete DayThreeTest run. Exclude the four warm-up events."""
import csv
import math
from pathlib import Path
from statistics import median
import sys


def p99(values):
    return sorted(values)[math.ceil(.99*len(values))-1]


def aggregate(directory):
    results = []
    with (directory/'runs.csv').open() as f:
        for row in csv.DictReader(f):
            if row['round']=='0':
                continue
            with (directory/(row['event']+'.csv')).open() as events:
                data = [list(map(float, fields)) for fields in csv.reader(events)]
            assert len(data)==int(row['count'])==len({r[0] for r in data})
            assert sum(int(row[name]) for name in ('confirmed','cancelled','sold'))==len(data)
            assert int(row['confirmed'])==int(row['stock'])
            user, start, ready, response, status, lag, terminal = zip(*data)
            assert sum(s==409 for s in status)==int(row['sold'])
            row['launchLagP99Ms'] = p99(lag)
            for label, a, b in [('queue',start,ready),('api',ready,response),
                                ('response',start,response),('terminal',start,terminal)]:
                times = [end-begin for begin,end in zip(a,b)]
                assert min(times)>=0
                row[label+'P99Ms'] = int(p99(times))
            row['drainMs'] = int(max(max(terminal),max(response))-min(start))
            results.append(row)
    assert len(results)==24
    with (directory/'summary.csv').open('w') as f:
        writer = csv.DictWriter(f,fieldnames=results[0].keys())
        writer.writeheader()
        writer.writerows(results)
    columns = ['queueP99Ms','apiP99Ms','responseP99Ms','terminalP99Ms','drainMs',
               'meanAcquireMs','peakPending','acquires','cancelled','sold','timeouts']
    print('stock version', *columns)
    for stock in ('400','30'):
        for v in '1234':
            group = [row for row in results if row['stock']==stock and row['version']==v]
            assert {row['round'] for row in group}=={'1','2','3'}
            print(stock, v, *(median(float(row[c]) for row in group) for c in columns))


if __name__ == '__main__':
    aggregate(Path(sys.argv[1]))
