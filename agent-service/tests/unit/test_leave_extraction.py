from datetime import date

import pytest

from app.agents.leave_extraction import LeaveExtraction, explicit_dates, explicit_duration, plan_leave

TODAY = date(2026, 11, 24)  # Tuesday (spec evaluation business clock)


def ext(leave="NOT_MENTIONED", start="NOT_MENTIONED", sw="NONE", end="NOT_MENTIONED", ew="NONE"):
    return LeaveExtraction(
        leaveType=leave, startReference=start, startWeekday=sw, endReference=end, endWeekday=ew
    )


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("幫我申請 2026-11-30 至 2026-12-02", [date(2026, 11, 30), date(2026, 12, 2)]),
        (
            "apply a annual leave from 2026-12-3 to 2026-12-6",
            [date(2026, 12, 3), date(2026, 12, 6)],
        ),
        ("2026/11/27 to 2026/11/30", [date(2026, 11, 27), date(2026, 11, 30)]),
        ("2026年12月1日至2026年12月3日", [date(2026, 12, 1), date(2026, 12, 3)]),
        ("12月1日到12月3日放年假", [date(2026, 12, 1), date(2026, 12, 3)]),
        ("1月5日至1月6日", [date(2027, 1, 5), date(2027, 1, 6)]),  # a month-day already past means next year
        ("12月30日至1月2日", [date(2026, 12, 30), date(2027, 1, 2)]),  # cross-year: Java then rejects it
        (
            "11月20日",
            [date(2026, 11, 20)],
        ),  # a few days back stays a past date for Java to reject (re-review R5)
        ("5月1日", [date(2027, 5, 1)]),  # more than half a year back: next year
        ("２０２６－１１－３０", [date(2026, 11, 30)]),  # full-width digits (NFKC)
        ("2026-02-30", []),  # invalid calendar date is ignored, never guessed
        ("幫我放假", []),
    ],
)
def test_explicit_dates(text, expected):
    assert explicit_dates(text, TODAY)[0] == expected


def test_a_day_of_a_date_is_never_a_duration():
    _, rest = explicit_dates("2026-12-03 請 3 日", TODAY)
    assert explicit_duration(rest) == 3
    _, rest = explicit_dates("12月3日", TODAY)
    assert explicit_duration(rest) is None


@pytest.mark.parametrize(
    ("text", "days"),
    [
        ("幫我申請 15 個工作日", 15),
        ("請 3 天假", 3),
        ("take 5 working days", 5),
        ("2 days off", 2),
        ("3 日或 4 日", None),
        ("幫我放假", None),
    ],
)
def test_explicit_duration(text, days):
    assert explicit_duration(text) == days


def test_h02_two_dates_become_the_range():
    p = plan_leave(
        "幫我申請 2026-11-30 至 2026-12-02", ext(start="EXPLICIT_DATE", end="EXPLICIT_DATE"), TODAY
    )
    assert (p.leave_type, p.start, p.end, p.missing) == ("ANNUAL", date(2026, 11, 30), date(2026, 12, 2), [])


def test_chat_english_leave_request_preserves_explicit_dates():
    p = plan_leave("apply a annual leave from 2026-12-3 to 2026-12-6", ext(), TODAY)
    assert (p.leave_type, p.start, p.end, p.missing) == ("ANNUAL", date(2026, 12, 3), date(2026, 12, 6), [])


def test_regex_dates_win_over_the_model():
    # the model claims "tomorrow"; the written dates are used
    p = plan_leave("2026-12-07 至 2026-12-08", ext(start="TOMORROW", end="SAME_DAY"), TODAY)
    assert (p.start, p.end) == (date(2026, 12, 7), date(2026, 12, 8))


def test_one_date_is_a_single_day():
    p = plan_leave("2026-12-01 請年假", ext(leave="ANNUAL", start="EXPLICIT_DATE"), TODAY)
    assert (p.start, p.end, p.missing) == (date(2026, 12, 1), date(2026, 12, 1), [])


def test_h06_nothing_to_go_on_asks_for_both_dates():
    p = plan_leave("幫我放假", ext(), TODAY)
    assert p.start is None and p.missing == ["START_DATE", "END_DATE"]


def test_h04_duration_only_is_kept_for_the_policy_check():
    p = plan_leave("幫我申請 15 個工作日", ext(), TODAY)
    assert p.start is None and p.duration == 15 and p.missing == ["START_DATE", "END_DATE"]


def test_relative_references():
    assert plan_leave("明天請假", ext(start="TOMORROW"), TODAY).start == date(2026, 11, 25)
    assert plan_leave("後天", ext(start="DAY_AFTER_TOMORROW", end="SAME_DAY"), TODAY).end == date(
        2026, 11, 26
    )
    p = plan_leave(
        "下星期一至星期三", ext(start="NEXT_WEEK", sw="MONDAY", end="WEEKDAY", ew="WEDNESDAY"), TODAY
    )
    assert (p.start, p.end) == (date(2026, 11, 30), date(2026, 12, 2))
    assert plan_leave("本星期五", ext(start="THIS_WEEK", sw="FRIDAY"), TODAY).start == date(2026, 11, 27)
    # THIS_WEEK without a weekday cannot be resolved: ask
    assert plan_leave("今個禮拜", ext(start="THIS_WEEK"), TODAY).missing == ["START_DATE", "END_DATE"]


def test_start_plus_duration_asks_for_the_end_instead_of_guessing_holidays():
    p = plan_leave("2026-12-01 起請 3 日", ext(start="EXPLICIT_DATE"), TODAY)
    assert p.start == date(2026, 12, 1) and p.end is None and p.missing == ["END_DATE"]


def test_model_claimed_explicit_date_without_one_in_the_text_asks():
    assert plan_leave("下個月某日", ext(start="EXPLICIT_DATE"), TODAY).missing == ["START_DATE", "END_DATE"]


def test_leave_type_keywords_win_and_unknown_means_annual():
    assert plan_leave("2026-12-01 病假", ext(leave="ANNUAL"), TODAY).leave_type == "SICK"
    assert plan_leave("2026-12-01 婚假", ext(), TODAY).leave_type == "OTHER"
    assert plan_leave("2026-12-01", ext(), TODAY).leave_type == "ANNUAL"
    assert plan_leave("2026-12-01 恩恤假", ext(), TODAY).leave_type == "OTHER"
    assert plan_leave("2026-12-01 unpaid leave", ext(), TODAY).leave_type == "OTHER"


@pytest.mark.parametrize("guess", ["SICK", "OTHER"])
def test_a_non_annual_model_guess_without_a_keyword_is_not_trusted(guess):
    # live H04 run 1: qwen3:4b labelled "幫我申請 15 個工作日" as OTHER -> UNSUPPORTED instead of the policy check
    p = plan_leave("幫我申請 15 個工作日", ext(leave=guess), TODAY)
    assert p.leave_type == "ANNUAL" and p.duration == 15
    assert plan_leave("2026-12-01", ext(leave=guess), TODAY).leave_type == "ANNUAL"


def test_more_than_two_dates_is_ambiguous():
    p = plan_leave("2026-12-01, 2026-12-03, 2026-12-05", ext(), TODAY)
    assert p.start is None and p.missing == ["START_DATE", "END_DATE"]


@pytest.mark.parametrize(
    "text",
    [
        "我病咗，2026-12-01 唔返工",
        "2026-12-01 唔舒服想休息",
        "2026-12-01 要睇醫生",
        "2026-12-01 發燒",
        "I'm unwell on 2026-12-01",
        "2026-12-01 doctor appointment",
    ],
)
def test_sick_wording_without_the_word_sick_leave_is_not_an_annual_draft(text):
    # re-review R4: these were refused before the keyword rule and must not become an annual-leave draft
    assert plan_leave(text, ext(leave="SICK"), TODAY).leave_type == "SICK"
    assert plan_leave(text, ext(), TODAY).leave_type == "SICK"


def test_ordinary_annual_wording_is_not_mistaken_for_sick_leave():
    for text in ["幫我申請 2026-12-01 嘅年假", "2026-12-01 放假去旅行", "I will take leave on 2026-12-01"]:
        assert plan_leave(text, ext(), TODAY).leave_type == "ANNUAL"


@pytest.mark.parametrize(
    "text",
    ["請年假陪阿媽睇醫生 12月3日", "12月3日放年假帶仔睇醫生", "annual leave to take my mum to the doctor"],
)
def test_an_explicit_annual_leave_wins_over_incidental_sick_wording(text):
    assert plan_leave(text, ext(), TODAY).leave_type == "ANNUAL"


@pytest.mark.parametrize("text", ["年假定病假都得 12月3日", "sick leave on 3 Dec, not annual"])
def test_an_explicit_sick_leave_still_wins_over_annual(text):
    assert plan_leave(text, ext(), TODAY).leave_type == "SICK"
