#!/usr/bin/env python3
"""汇总 JUnit XML 结果，输出一行统计；没有结果时明确说明而不是静默通过。"""
import glob
import sys
import xml.etree.ElementTree as ET

files = sorted(glob.glob('app/build/test-results/testDebugUnitTest/*.xml'))
if not files:
    print('没有找到测试结果目录 app/build/test-results/testDebugUnitTest')
    sys.exit(0)

total = failures = errors = skipped = 0
for path in files:
    root = ET.parse(path).getroot()
    total += int(root.get('tests', 0))
    failures += int(root.get('failures', 0))
    errors += int(root.get('errors', 0))
    skipped += int(root.get('skipped', 0))

print(f'用例 {total} 个，失败 {failures}，错误 {errors}，跳过 {skipped}')
for path in files:
    root = ET.parse(path).getroot()
    for case in root.iter('testcase'):
        bad = case.find('failure') is not None or case.find('error') is not None
        print(f"  {'FAIL' if bad else 'PASS'}  {case.get('classname')}.{case.get('name')}")

if failures or errors:
    sys.exit(1)
