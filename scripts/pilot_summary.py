"""Show one complete, audited short run without changing the formal publication."""
import os
import sys
from pathlib import Path

from ci_experiment import cell_name
from run_experiment import ORMS, cases, pilot_findings, read_json


def summary(directory):
    """Recompute the reviewed findings and reject failed, missing or extra cells."""
    review = read_json(directory / 'pilot-review.json')
    findings = pilot_findings(directory / 'pilot')
    if findings != review['findings'] or any(item['status'] != 'PASS' for item in findings):
        raise ValueError('Pilot evidence differs from its successful review')
    scores = {item['cell']: item['meanUS'] for item in findings}
    lines = [f"### MySQL pilot for `{review['candidateGitSha']}`",
             'One fork per cell. Mean µs/op, lower is faster. Writes measure a whole transaction.',
             '', '| Workload | Rows | ' + ' | '.join(ORMS) + ' |', '|---|---:|' + '---:|' * len(ORMS)]
    for kind, params in cases('pilot'):
        values = []
        for orm in ORMS:
            item = dict(kind=kind, block=1, params=dict(orm=orm, **params))
            values.append(f"{scores.pop(cell_name(item) + '.status.json'):.3f}")
        rows = params.get('resultRows', params.get('transactionRows'))
        lines.append(f"| {params.get('projection', 'insert')} | {rows} | " + ' | '.join(values) + ' |')
    if scores:
        raise ValueError('Unexpected pilot cells')
    return lines


if __name__ == '__main__':
    report = summary(Path(sys.argv[1]))
    with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as output:
        print(*report, sep='\n', file=output)
    # Expose only fixed labels and aggregate timings, never runner logs or DB configuration.
    print('::notice title=Pilot mean us per operation::' + '%0A'.join(report[3:]))
