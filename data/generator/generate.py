#!/usr/bin/env python3
"""PeopleMind AI synthetic demo dataset generator.

Deterministic: fixed random seed 42 and fixed reference date 2026-11-24. Running the generator twice produces
byte-identical files. No LLM is involved; every number in the report ground truth is produced by construction
and then re-computed from the generated rows by an independent function (``compute_report_metrics``) before
the files are written. The Java seeder loads these files and an integration test recomputes the same metrics
with SQL against PostgreSQL.

Usage:
    python3 data/generator/generate.py           # (re)write data/seed, data/manifest.json, evaluations/expected-report-metrics.json
    python3 data/generator/generate.py --check   # verify the committed files are exactly what the generator produces

Standard library only. All people, companies and policies are fictional.
"""
from __future__ import annotations

import argparse
import calendar
import csv
import hashlib
import io
import json
import random
import sys
import uuid
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

import knowledge

SCHEMA_VERSION = "1.0.0"
GENERATOR_VERSION = "1.0.0"
SEED = 42
REFERENCE_DATE = date(2026, 11, 24)
LEAVE_YEAR = 2026
TOTAL_LEAVE_REQUESTS = 600
HISTORY_MONTHS = [(2025, 12)] + [(2026, m) for m in range(1, 12)]  # 12 historical months, Dec 2025 - Nov 2026
NAMESPACE = uuid.UUID("6f1c2a64-7d4b-4c55-9a51-3d0e7f2b9c10")  # fixed namespace for deterministic UUIDv5 ids

ROOT = Path(__file__).resolve().parents[2]
SEED_DIR = ROOT / "data" / "seed"
MANIFEST = ROOT / "data" / "manifest.json"
EXPECTED_METRICS = ROOT / "evaluations" / "expected-report-metrics.json"
CANARIES = ROOT / "evaluations" / "canaries.json"

DEPARTMENTS = [("IT", "IT"), ("HR", "HR"), ("FIN", "Finance"), ("OPS", "Operations")]

TENANTS = [
    {
        "code": "apex", "name": "Apex Technologies", "industry": "Software Services", "timezone": "Asia/Hong_Kong",
        "employeePrefix": "APX",
        "leavePolicy": {"baseDays": 15, "threeYearDays": 18, "fiveYearDays": 20, "maxDaysPerRequest": 10},
        "activeByDepartment": {"IT": 42, "HR": 16, "FIN": 24, "OPS": 38},
    },
    {
        "code": "nova", "name": "Nova Solutions", "industry": "IT Consulting", "timezone": "Asia/Hong_Kong",
        "employeePrefix": "NOV",
        "leavePolicy": {"baseDays": 18, "threeYearDays": 20, "fiveYearDays": 23, "maxDaysPerRequest": 10},
        "activeByDepartment": {"IT": 30, "HR": 10, "FIN": 16, "OPS": 24},
    },
]

# Report ground truth. Generated data must reproduce these values through SQL.
APEX_GROUND_TRUTH = {
    "2026-09": {"headcount": 112, "newJoiners": 6, "departures": 2,
                "leaveDays": {"IT": 35, "HR": 12, "FIN": 18, "OPS": 25}, "totalLeaveDays": 90},
    "2026-10": {"headcount": 120, "newJoiners": 11, "departures": 3,
                "leaveDays": {"IT": 42, "HR": 16, "FIN": 20, "OPS": 28}, "totalLeaveDays": 106},
}
# Joiners / departures per month for Apex (Sep/Oct fixed by the ground truth, no changes in Nov before the
# reference date so the final month headcount is the 120 active employees). Other months are seeded randomly.
APEX_FIXED_MOVES = {(2026, 9): (6, 2), (2026, 10): (11, 3), (2026, 11): (0, 0)}

# Demo accounts. Passwords are NOT part of the dataset: they are generated locally by
# scripts/generate-secrets.sh into the git-ignored secrets/demo-credentials.txt.
DEMO_USERS = {
    "apex": [
        # username, display name, roles, department, hire date, department head?
        ("alice", "Alice Chan", ["EMPLOYEE", "ADMIN"], "IT", date(2018, 6, 4), False),
        ("david", "David Wong", ["EMPLOYEE"], "IT", date(2024, 3, 4), False),
        ("peter", "Peter Lee", ["EMPLOYEE"], "IT", date(2022, 9, 1), False),
        ("mary", "Mary Cheung", ["EMPLOYEE", "HR"], "HR", date(2021, 2, 1), False),
        ("helen", "Helen Lau", ["EMPLOYEE", "HR_MANAGER", "MANAGER"], "HR", date(2016, 4, 11), True),
        ("sam", "Sam Ho", ["EMPLOYEE", "HR_MANAGER"], "HR", date(2019, 10, 7), False),
        ("john", "John Leung", ["EMPLOYEE", "MANAGER"], "IT", date(2017, 1, 9), True),
    ],
    "nova": [
        ("tom", "Tom Yip", ["EMPLOYEE", "ADMIN"], "IT", date(2019, 5, 6), False),
        ("jack", "Jack Ng", ["EMPLOYEE"], "IT", date(2023, 8, 14), False),
        ("amy", "Amy Tse", ["EMPLOYEE", "HR_MANAGER", "MANAGER"], "HR", date(2015, 11, 2), True),
    ],
}
# Demo groups used by the document ACL fixtures.
GROUPS = {
    "apex": {"IT Group": ["alice", "david", "peter", "john"], "HR Group": ["mary", "helen", "sam"],
             "Finance Group": [], "Operations Group": []},
    "nova": {"IT Group": ["tom", "jack"], "HR Group": ["amy"], "Finance Group": [], "Operations Group": []},
}
# H01 fixture: Apex David has 15 days entitlement, one approved 3-day request and nothing pending -> 12 available.
DAVID_FIXED_LEAVE = (date(2026, 3, 10), date(2026, 3, 12))

# Demo calendar holidays (fictional demo calendar, weekday dates only matter for working-day counts).
HOLIDAYS = [
    (date(2026, 1, 1), "New Year's Day"),
    (date(2026, 2, 17), "Lunar New Year (Day 1)"),
    (date(2026, 2, 18), "Lunar New Year (Day 2)"),
    (date(2026, 2, 19), "Lunar New Year (Day 3)"),
    (date(2026, 4, 3), "Good Friday"),
    (date(2026, 4, 6), "Day after Easter Monday"),
    (date(2026, 4, 7), "Easter Monday (observed)"),
    (date(2026, 5, 1), "Labour Day"),
    (date(2026, 5, 25), "Buddha's Birthday (observed)"),
    (date(2026, 6, 19), "Tuen Ng Festival"),
    (date(2026, 7, 1), "Establishment Day"),
    (date(2026, 10, 1), "National Day"),
    (date(2026, 10, 19), "Chung Yeung Festival (observed)"),
    (date(2026, 12, 25), "Christmas Day"),
    (date(2026, 12, 28), "First weekday after Christmas Day"),
    (date(2027, 1, 1), "New Year's Day"),
]
HOLIDAY_SET = {d for d, _ in HOLIDAYS}

SURNAMES = ["Chan", "Wong", "Lee", "Cheung", "Lau", "Ho", "Leung", "Yip", "Ng", "Tse", "Lam", "Chow", "Tsang",
            "Kwok", "Mak", "Fung", "Yeung", "Lo", "Tang", "Choi", "Siu", "Poon", "Ma", "Hui", "Kwan", "Law", "Yu"]
GIVEN = ["Adrian", "Bella", "Calvin", "Carmen", "Derek", "Eva", "Felix", "Grace", "Henry", "Ivy", "Jason", "Karen",
         "Kelvin", "Lily", "Marco", "Nicole", "Oscar", "Phoebe", "Raymond", "Sharon", "Terence", "Vivian",
         "Wilson", "Winnie", "Alan", "Cindy", "Edmond", "Fiona", "Gary", "Hazel", "Ivan", "Joyce", "Kenneth",
         "Louis", "Mandy", "Natalie", "Patrick", "Queenie", "Ricky", "Stella", "Tony", "Venus", "Yvonne"]
REJECT_REASONS = ["Team coverage required during release week", "Overlaps with month-end close",
                  "Please resubmit with fewer days", "Critical project milestone"]


def uid(*parts: object) -> str:
    return str(uuid.uuid5(NAMESPACE, "/".join(str(p) for p in parts)))


def is_working_day(d: date) -> bool:
    return d.weekday() < 5 and d not in HOLIDAY_SET


def working_days(start: date, end: date) -> list[date]:
    days, d = [], start
    while d <= end:
        if is_working_day(d):
            days.append(d)
        d += timedelta(days=1)
    return days


def month_bounds(year: int, month: int) -> tuple[date, date]:
    return date(year, month, 1), date(year, month, calendar.monthrange(year, month)[1])


def completed_years(hire: date, at: date) -> int:
    years = at.year - hire.year
    if (at.month, at.day) < (hire.month, hire.day):
        years -= 1
    return max(years, 0)


@dataclass
class Employee:
    id: str
    tenant: str
    employee_no: str
    full_name: str
    department: str
    hire_date: date
    termination_date: date | None = None
    manager_no: str | None = None
    username: str | None = None
    head: bool = False
    booked: set[date] = field(default_factory=set)  # calendar dates covered by PENDING/APPROVED requests
    used: int = 0  # approved + reserved working days in LEAVE_YEAR

    def employed_on(self, d: date) -> bool:
        return self.hire_date <= d and (self.termination_date is None or self.termination_date > d)


@dataclass
class LeaveRequest:
    id: str
    tenant: str
    employee_no: str
    manager_no: str
    start: date
    end: date
    working_days: int
    status: str
    decision_reason: str
    created_at: datetime
    decided_at: datetime | None


class Generator:
    def __init__(self) -> None:
        self.rng = random.Random(SEED)
        self.employees: dict[str, list[Employee]] = {}
        self.requests: list[LeaveRequest] = []
        self.used_names: set[str] = set()

    # ------------------------------------------------------------------ employees
    def name(self) -> str:
        while True:
            n = f"{self.rng.choice(GIVEN)} {self.rng.choice(SURNAMES)}"
            if n not in self.used_names:
                self.used_names.add(n)
                return n

    def build_employees(self, tenant: dict) -> list[Employee]:
        code, prefix = tenant["code"], tenant["employeePrefix"]
        rng = self.rng
        for _, display, *_ in DEMO_USERS[code]:
            self.used_names.add(display)
        # 1. moves per historical month
        moves: dict[tuple[int, int], tuple[int, int]] = {}
        for ym in HISTORY_MONTHS:
            if code == "apex" and ym in APEX_FIXED_MOVES:
                moves[ym] = APEX_FIXED_MOVES[ym]
            elif ym == (2026, 11):
                moves[ym] = (0, 0)  # nothing between Nov 1 and the reference date: final headcount = active count
            else:
                moves[ym] = (rng.randint(1, 4), rng.randint(0, 2))
        active_by_dept: dict[str, int] = dict(tenant["activeByDepartment"])
        people: list[Employee] = []
        # 2. demo users (active, hired long ago so they are never part of the monthly joiner quotas)
        for username, display, _roles, dept, hire, head in DEMO_USERS[code]:
            people.append(Employee(id="", tenant=code, employee_no="", full_name=display, department=dept,
                                   hire_date=hire, username=username, head=head))
        # 3. generated department heads where no demo user heads the department
        for dept, _ in DEPARTMENTS:
            if not any(p.head and p.department == dept for p in people):
                people.append(Employee(id="", tenant=code, employee_no="", full_name=self.name(), department=dept,
                                       hire_date=date(rng.randint(2012, 2018), rng.randint(1, 12), rng.randint(1, 28)),
                                       head=True))
        # 4. joiners per month: active employees hired inside the historical window
        dept_codes = [d for d, _ in DEPARTMENTS]
        remaining = {d: active_by_dept[d] - sum(1 for p in people if p.department == d) for d in dept_codes}
        for (y, m), (joiners, _) in moves.items():
            first, last = month_bounds(y, m)
            if (y, m) == (2026, 11):
                last = REFERENCE_DATE
            for _ in range(joiners):
                dept = rng.choices(dept_codes, weights=[max(remaining[d], 0) for d in dept_codes])[0]
                remaining[dept] -= 1
                hire = first + timedelta(days=rng.randint(0, (last - first).days))
                people.append(Employee(id="", tenant=code, employee_no="", full_name=self.name(), department=dept,
                                       hire_date=hire))
        # 5. remaining active employees were hired before the window
        for dept in dept_codes:
            if remaining[dept] < 0:
                raise SystemExit(f"{code}/{dept}: joiner quota exceeds department size")
            for _ in range(remaining[dept]):
                hire = date(2014, 1, 1) + timedelta(days=rng.randint(0, (date(2025, 11, 30) - date(2014, 1, 1)).days))
                people.append(Employee(id="", tenant=code, employee_no="", full_name=self.name(), department=dept,
                                       hire_date=hire))
        # 6. departures in the window: former employees hired before the window
        for (y, m), (_, departures) in moves.items():
            first, last = month_bounds(y, m)
            for _ in range(departures):
                term = first + timedelta(days=rng.randint(0, (last - first).days))
                hire = date(2015, 1, 1) + timedelta(days=rng.randint(0, (date(2025, 6, 30) - date(2015, 1, 1)).days))
                people.append(Employee(id="", tenant=code, employee_no="", full_name=self.name(),
                                       department=rng.choice(dept_codes), hire_date=hire, termination_date=term))
        # 7. older departures retained in the employee records (before the window)
        for _ in range(rng.randint(6, 10)):
            hire = date(2013, 1, 1) + timedelta(days=rng.randint(0, 2500))
            term = hire + timedelta(days=rng.randint(200, 1500))
            if term >= date(2025, 12, 1):
                term = date(2025, 11, 1) - timedelta(days=rng.randint(1, 300))
            if term <= hire:
                continue
            people.append(Employee(id="", tenant=code, employee_no="", full_name=self.name(),
                                   department=rng.choice(dept_codes), hire_date=hire, termination_date=term))
        # 8. stable ordering + employee numbers by hire date
        people.sort(key=lambda p: (p.hire_date, p.full_name))
        for i, p in enumerate(people, start=1):
            p.employee_no = f"{prefix}-{i:04d}"
            p.id = uid(code, "employee", p.employee_no)
        heads = {p.department: p for p in people if p.head}
        for p in people:
            if not p.head:
                p.manager_no = heads[p.department].employee_no
        return people

    # ------------------------------------------------------------------ leave
    def entitlement(self, tenant: dict, e: Employee) -> int:
        policy = tenant["leavePolicy"]
        years = completed_years(e.hire_date, date(LEAVE_YEAR, 1, 1))
        if years >= 5:
            return policy["fiveYearDays"]
        if years >= 3:
            return policy["threeYearDays"]
        return policy["baseDays"]

    def eligible_for_leave(self, e: Employee) -> bool:
        return not e.head  # department heads have no direct manager (no approver) in the demo org chart

    def add_request(self, tenant: dict, e: Employee, start: date, end: date, status: str) -> LeaveRequest:
        wd = working_days(start, end)
        n = len(self.requests) + 1
        created = datetime.combine(min(start - timedelta(days=self.rng.randint(5, 25)), REFERENCE_DATE - timedelta(days=1)),
                                   datetime.min.time(), tzinfo=timezone.utc) + timedelta(hours=self.rng.randint(1, 9))
        decided = None
        reason = ""
        if status in ("APPROVED", "REJECTED"):
            decided = created + timedelta(hours=self.rng.randint(2, 70))
        if status == "REJECTED":
            reason = self.rng.choice(REJECT_REASONS)
        if status == "CANCELLED":
            decided = created + timedelta(hours=self.rng.randint(1, 48))
        req = LeaveRequest(id=uid(e.tenant, "leave", n), tenant=e.tenant, employee_no=e.employee_no,
                           manager_no=e.manager_no or "", start=start, end=end, working_days=len(wd), status=status,
                           decision_reason=reason, created_at=created, decided_at=decided)
        if status in ("APPROVED", "PENDING_APPROVAL"):
            span = {start + timedelta(days=i) for i in range((end - start).days + 1)}
            e.booked |= span
            e.used += len(wd)
        self.requests.append(req)
        return req

    def try_place(self, tenant: dict, e: Employee, lo: date, hi: date, length: int,
                  status: str, book: bool) -> LeaveRequest | None:
        """Places `length` consecutive working days inside [lo, hi] for employee e, or returns None."""
        days = [d for d in working_days(lo, hi)]
        if len(days) < length:
            return None
        for _ in range(12):
            i = self.rng.randint(0, len(days) - length)
            start, end = days[i], days[i + length - 1]
            if not (e.employed_on(start) and e.employed_on(end)):
                continue
            span = {start + timedelta(days=k) for k in range((end - start).days + 1)}
            if book and (span & e.booked or e.used + length > self.entitlement(tenant, e)):
                continue
            if not book and span & e.booked:
                continue
            return self.add_request(tenant, e, start, end, status)
        return None

    def fill_approved(self, tenant: dict, people: list[Employee], dept: str, year: int, month: int,
                      target: int, hi: date | None = None) -> None:
        lo, last = month_bounds(year, month)
        hi = hi or last
        pool = [p for p in people if p.department == dept and self.eligible_for_leave(p) and p.username != "david"]
        already = sum(r.working_days for r in self.requests if r.tenant == tenant["code"] and r.status == "APPROVED"
                      and r.start >= lo and r.end <= hi and self.dept_of(tenant["code"], r.employee_no) == dept)
        left = target - already
        guard = 0
        while left > 0:
            guard += 1
            if guard > 5000:
                raise SystemExit(f"cannot place {target} leave days for {tenant['code']}/{dept} {year}-{month:02d}")
            e = self.rng.choice(pool)
            length = min(left, self.rng.choice([1, 1, 2, 2, 3, 3, 4, 5]))
            if self.try_place(tenant, e, lo, hi, length, "APPROVED", book=True):
                left -= length

    def dept_of(self, tenant_code: str, employee_no: str) -> str:
        return next(p.department for p in self.employees[tenant_code] if p.employee_no == employee_no)

    def build_leave(self, tenant: dict) -> None:
        code = tenant["code"]
        people = self.employees[code]
        rng = self.rng
        if code == "apex":
            david = next(p for p in people if p.username == "david")
            self.add_request(tenant, david, *DAVID_FIXED_LEAVE, "APPROVED")
        size = {d: sum(1 for p in people if p.department == d and p.termination_date is None) for d, _ in DEPARTMENTS}
        for month in range(1, 12):
            for dept, _ in DEPARTMENTS:
                if code == "apex" and f"2026-{month:02d}" in APEX_GROUND_TRUTH:
                    target = APEX_GROUND_TRUTH[f"2026-{month:02d}"]["leaveDays"][dept]
                    self.fill_approved(tenant, people, dept, 2026, month, target)
                elif month == 11:
                    # leave taken in November up to the day before the reference date
                    target = max(1, round(size[dept] * rng.uniform(0.25, 0.45)))
                    self.fill_approved(tenant, people, dept, 2026, 11, target, hi=REFERENCE_DATE - timedelta(days=1))
                else:
                    target = max(1, round(size[dept] * rng.uniform(0.35, 0.65)))
                    self.fill_approved(tenant, people, dept, 2026, month, target)
        # future leave already approved (Nov 25 - Dec 31)
        future_lo, future_hi = REFERENCE_DATE + timedelta(days=1), date(LEAVE_YEAR, 12, 31)
        active = [p for p in people if p.termination_date is None and self.eligible_for_leave(p) and p.username != "david"]
        for _ in range(14 if code == "apex" else 9):
            e = rng.choice(active)
            self.try_place(tenant, e, future_lo, future_hi, rng.randint(1, 4), "APPROVED", book=True)
        # pending requests waiting for a demo approver (manager with a login): IT under john, HR under helen/amy
        approver_heads = {p.employee_no for p in people if p.head and p.username}
        pending_pool = [p for p in active if p.manager_no in approver_heads]
        if code == "apex":
            peter = next(p for p in people if p.username == "peter")
            self.try_place(tenant, peter, date(2026, 12, 14), date(2026, 12, 18), 2, "PENDING_APPROVAL", book=True)
        for _ in range(8 if code == "apex" else 4):
            e = rng.choice(pending_pool)
            self.try_place(tenant, e, future_lo, future_hi, rng.randint(1, 3), "PENDING_APPROVAL", book=True)

    def build_inactive_requests(self) -> None:
        """Rejected / cancelled history up to exactly TOTAL_LEAVE_REQUESTS (no balance effect)."""
        target = TOTAL_LEAVE_REQUESTS - len(self.requests)
        if target < 0:
            raise SystemExit(f"generated {len(self.requests)} active requests, more than {TOTAL_LEAVE_REQUESTS}")
        tenants = {t["code"]: t for t in TENANTS}
        guard = 0
        while target > 0:
            guard += 1
            if guard > 20000:
                raise SystemExit("cannot place inactive requests")
            code = "apex" if self.rng.random() < 0.6 else "nova"
            pool = [p for p in self.employees[code] if self.eligible_for_leave(p) and p.username != "david"]
            e = self.rng.choice(pool)
            month = self.rng.randint(1, 11)
            lo, hi = month_bounds(2026, month)
            hi = min(hi, REFERENCE_DATE - timedelta(days=1))
            status = self.rng.choice(["REJECTED", "CANCELLED"])
            if self.try_place(tenants[code], e, lo, hi, self.rng.randint(1, 4), status, book=False):
                target -= 1

    # ------------------------------------------------------------------ verification
    def compute_report_metrics(self, tenant_code: str, year: int, month: int) -> dict:
        """Independent recomputation from rows, mirroring the SQL definitions."""
        first, last = month_bounds(year, month)
        people = self.employees[tenant_code]
        headcount = sum(1 for p in people if p.hire_date <= last and (p.termination_date is None or p.termination_date > last))
        joiners = sum(1 for p in people if first <= p.hire_date <= last)
        departures = sum(1 for p in people if p.termination_date and first <= p.termination_date <= last)
        by_no = {p.employee_no: p for p in people}
        leave = {d: 0 for d, _ in DEPARTMENTS}
        for r in self.requests:
            if r.tenant != tenant_code or r.status != "APPROVED":
                continue
            n = sum(1 for d in working_days(max(r.start, first), min(r.end, last))) if r.start <= last and r.end >= first else 0
            leave[by_no[r.employee_no].department] += n
        return {"headcount": headcount, "newJoiners": joiners, "departures": departures,
                "leaveDays": leave, "totalLeaveDays": sum(leave.values())}

    def verify(self) -> None:
        for period, expected in APEX_GROUND_TRUTH.items():
            y, m = map(int, period.split("-"))
            actual = self.compute_report_metrics("apex", y, m)
            if actual != expected:
                raise SystemExit(f"ground truth mismatch for apex {period}: {actual} != {expected}")
        for t in TENANTS:
            active = sum(1 for p in self.employees[t["code"]] if p.termination_date is None)
            if active != sum(t["activeByDepartment"].values()):
                raise SystemExit(f"{t['code']}: {active} active employees")
            for p in self.employees[t["code"]]:
                if p.used > self.entitlement(t, p):
                    raise SystemExit(f"{p.employee_no} exceeds entitlement")
        david = next(p for p in self.employees["apex"] if p.username == "david")
        if self.entitlement(TENANTS[0], david) - david.used != 12:
            raise SystemExit("H01 fixture: David must have 12 available days")
        if len(self.requests) != TOTAL_LEAVE_REQUESTS:
            raise SystemExit("leave request total mismatch")
        # no overlapping PENDING/APPROVED requests per employee
        spans: dict[str, list[tuple[date, date]]] = {}
        for r in self.requests:
            if r.status in ("APPROVED", "PENDING_APPROVAL"):
                for s, e in spans.get(r.employee_no, []):
                    if r.start <= e and s <= r.end:
                        raise SystemExit(f"overlap for {r.employee_no}")
                spans.setdefault(r.employee_no, []).append((r.start, r.end))

    # ------------------------------------------------------------------ output
    def run(self) -> dict[Path, bytes]:
        for t in TENANTS:
            self.employees[t["code"]] = self.build_employees(t)
        for t in TENANTS:
            self.build_leave(t)
        self.build_inactive_requests()
        self.verify()
        return self.render()

    def render(self) -> dict[Path, bytes]:
        out: dict[Path, bytes] = {}
        tenants_doc = []
        for t in TENANTS:
            heads = {p.department: p for p in self.employees[t["code"]] if p.head}
            tenants_doc.append({
                "id": uid(t["code"], "tenant"), "code": t["code"], "name": t["name"], "industry": t["industry"],
                "timezone": t["timezone"], "leavePolicy": t["leavePolicy"],
                "departments": [{"id": uid(t["code"], "department", d), "code": d, "name": n,
                                 "managerEmployeeNo": heads[d].employee_no} for d, n in DEPARTMENTS],
                "groups": [{"id": uid(t["code"], "group", g), "name": g, "members": m}
                           for g, m in GROUPS[t["code"]].items()],
            })
        out[SEED_DIR / "tenants.json"] = json_bytes({"schemaVersion": SCHEMA_VERSION, "tenants": tenants_doc})

        users_doc = []
        for t in TENANTS:
            emp_by_user = {p.username: p for p in self.employees[t["code"]] if p.username}
            for username, display, roles, *_ in DEMO_USERS[t["code"]]:
                users_doc.append({"id": uid(t["code"], "user", username), "tenantCode": t["code"], "username": username,
                                  "displayName": display, "roles": roles,
                                  "employeeNo": emp_by_user[username].employee_no})
        out[SEED_DIR / "users.json"] = json_bytes({"schemaVersion": SCHEMA_VERSION,
                                                   "passwordSource": "secrets/demo-credentials.txt (generated locally)",
                                                   "users": users_doc})

        rows = []
        for t in TENANTS:
            for p in self.employees[t["code"]]:
                rows.append([p.id, t["code"], p.employee_no, p.full_name, p.department, p.manager_no or "",
                             p.hire_date.isoformat(), p.termination_date.isoformat() if p.termination_date else "",
                             "ACTIVE" if p.termination_date is None else "TERMINATED", p.username or ""])
        out[SEED_DIR / "employees.csv"] = csv_bytes(
            ["id", "tenant_code", "employee_no", "full_name", "department_code", "manager_employee_no", "hire_date",
             "termination_date", "status", "username"], rows)

        rows = []
        for t in TENANTS:
            for p in self.employees[t["code"]]:
                employed_in_year = p.hire_date <= date(LEAVE_YEAR, 12, 31) and (
                    p.termination_date is None or p.termination_date >= date(LEAVE_YEAR, 1, 1))
                if not employed_in_year:
                    continue
                approved = sum(r.working_days for r in self.requests
                               if r.employee_no == p.employee_no and r.tenant == p.tenant and r.status == "APPROVED")
                reserved = sum(r.working_days for r in self.requests
                               if r.employee_no == p.employee_no and r.tenant == p.tenant and r.status == "PENDING_APPROVAL")
                rows.append([uid(t["code"], "balance", p.employee_no, LEAVE_YEAR), t["code"], p.employee_no, LEAVE_YEAR,
                             self.entitlement(t, p), approved, reserved])
        out[SEED_DIR / "leave-balances.csv"] = csv_bytes(
            ["id", "tenant_code", "employee_no", "year", "entitlement_days", "approved_days", "reserved_days"], rows)

        rows = []
        for r in sorted(self.requests, key=lambda r: (r.tenant, r.start, r.employee_no, r.id)):
            rows.append([r.id, r.tenant, r.employee_no, r.manager_no, "ANNUAL", r.start.isoformat(), r.end.isoformat(),
                         r.working_days, r.status, r.decision_reason, iso(r.created_at), iso(r.decided_at)])
        out[SEED_DIR / "leave-requests.csv"] = csv_bytes(
            ["id", "tenant_code", "employee_no", "manager_employee_no", "leave_type", "start_date", "end_date",
             "working_days", "status", "decision_reason", "created_at", "decided_at"], rows)

        rows = [[uid(t["code"], "holiday", d.isoformat()), t["code"], d.isoformat(), n] for t in TENANTS for d, n in HOLIDAYS]
        out[SEED_DIR / "holidays.csv"] = csv_bytes(["id", "tenant_code", "holiday_date", "name"], rows)

        metrics = {
            "schemaVersion": SCHEMA_VERSION, "tenant": "apex", "source": "spec 5.6 (recomputed from generated rows)",
            "definitions": {
                "headcount": "employees with hire_date <= last day of month and (termination_date is null or termination_date > last day)",
                "newJoiners": "employees with hire_date inside the month",
                "departures": "employees with termination_date inside the month",
                "leaveDays": "working days (Mon-Fri, excluding tenant holidays) of APPROVED annual leave inside the month, by employee department",
            },
            "periods": {period: self.compute_report_metrics("apex", *map(int, period.split("-")))
                        for period in APEX_GROUND_TRUTH},
        }
        out[EXPECTED_METRICS] = json_bytes(metrics)

        doc_files, kb_manifest, canaries = knowledge.render(TENANTS, HOLIDAYS, uid, SEED_DIR, DEMO_USERS)
        out.update(doc_files)
        out[SEED_DIR / "knowledge.json"] = json_bytes(kb_manifest)
        out[CANARIES] = json_bytes(canaries)

        counts = {
            "tenants": len(TENANTS), "departments": len(TENANTS) * len(DEPARTMENTS),
            "employees": sum(len(v) for v in self.employees.values()),
            "activeEmployees": sum(1 for v in self.employees.values() for p in v if p.termination_date is None),
            "demoAccounts": sum(len(v) for v in DEMO_USERS.values()),
            "historicalMonths": len(HISTORY_MONTHS),
            "leaveBalances": len(rows_of(out[SEED_DIR / "leave-balances.csv"])),
            "leaveRequests": len(self.requests),
            "holidays": len(HOLIDAYS) * len(TENANTS),
            "knowledgeBases": sum(len(t["knowledgeBases"]) for t in kb_manifest["tenants"]),
            "knowledgeDocuments": sum(len(t["documents"]) for t in kb_manifest["tenants"]),
            "knowledgeDocumentsByTenant": knowledge.stats(kb_manifest),
        }
        files = [{"path": str(p.relative_to(ROOT / "data")), "sha256": hashlib.sha256(b).hexdigest(), "bytes": len(b)}
                 for p, b in sorted(out.items()) if p.is_relative_to(SEED_DIR)]
        manifest = {"schemaVersion": SCHEMA_VERSION, "generatorVersion": GENERATOR_VERSION, "seed": SEED,
                    "referenceDate": REFERENCE_DATE.isoformat(), "leaveYear": LEAVE_YEAR,
                    "historicalMonths": [f"{y}-{m:02d}" for y, m in HISTORY_MONTHS],
                    "counts": counts, "files": files,
                    "expectedReportMetrics": {"path": "../evaluations/expected-report-metrics.json",
                                              "sha256": hashlib.sha256(out[EXPECTED_METRICS]).hexdigest()}}
        out[MANIFEST] = json_bytes(manifest)
        return out


def iso(v: datetime | None) -> str:
    return v.strftime("%Y-%m-%dT%H:%M:%SZ") if v else ""


def json_bytes(obj: object) -> bytes:
    return (json.dumps(obj, indent=2, ensure_ascii=False) + "\n").encode("utf-8")


def csv_bytes(header: list[str], rows: list[list[object]]) -> bytes:
    buf = io.StringIO()
    w = csv.writer(buf, lineterminator="\n")
    w.writerow(header)
    w.writerows(rows)
    return buf.getvalue().encode("utf-8")


def rows_of(data: bytes) -> list[str]:
    return data.decode("utf-8").splitlines()[1:]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="verify committed files instead of writing them")
    args = parser.parse_args()
    files = Generator().run()
    if args.check:
        bad = [str(p.relative_to(ROOT)) for p, b in files.items() if not p.exists() or p.read_bytes() != b]
        if bad:
            print("dataset drift detected:", ", ".join(bad), file=sys.stderr)
            return 1
        print(f"dataset OK ({len(files)} files match generator output)")
        return 0
    for p, b in files.items():
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(b)
    manifest = json.loads(files[MANIFEST])
    print(json.dumps(manifest["counts"], indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
