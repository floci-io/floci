#!/usr/bin/env python3
"""Tests for fetch_bedrock_runtime_required_actions.py, on the Service Reference and pages in the Amazon Bedrock API
reference's markup."""
from __future__ import annotations

import json

import pytest

import fetch_bedrock_runtime_required_actions as f


def operation(name: str, *actions: str, client: str = "bedrock-runtime") -> dict:
    return {"Name": name, "SDK": [{"Name": client, "Package": "Boto3"}],
            "AuthorizedActions": [{"Service": "bedrock", "Name": action} for action in actions]}


REFERENCE = {
    "Actions": [{"Name": name} for name in ("ApplyGuardrail", "InvokeModel", "InvokeTool", "RetrieveAndGenerate")],
    "Operations": [
        operation("Converse", "ApplyGuardrail", "InvokeModel", "InvokeTool"),
        # An operation of its own action's name and one listed with one action have no required action read, and one
        # of another client has no page read.
        operation("InvokeModel", "ApplyGuardrail", "InvokeModel"),
        operation("InvokeModelWithBidirectionalStream", "InvokeModel"),
        operation("ConverseStream", "InvokeModel"),
        operation("InvokeModelWithResponseStream", "InvokeModel"),
        operation("RetrieveAndGenerateStream", "RetrieveAndGenerate", "InvokeModel", client="bedrock-agent-runtime"),
        # An operation of the control plane, whose request the guide's view page names what it reads in.
        operation("GetInferenceProfile", "GetInferenceProfile", client="bedrock"),
    ],
}
REQUIRES = ('<p>This operation requires permission for the <code class="code">bedrock:InvokeModel</code> action on '
            'both the inference target and the project.\n      If you omit <code class="code">projectIdentifier</code> '
            'or specify <code class="code">default</code>, this includes permission on the default project for your '
            'account.</p>')
DENY = ('<div class="awsdocs-note-text"><p>To deny all inference access to resources that you specify in the modelId '
        'field, you\n need to deny access to the <code class="code">bedrock:InvokeModel</code> and\n <code class="code">'
        'bedrock:InvokeModelWithResponseStream</code> actions.</p></div>')


def page(*paragraphs: str) -> str:
    return (f'<div id="main-col-body"><h1>Converse</h1><p>Sends messages to the specified model.</p>'
            f'{"".join(paragraphs)}</div><div class="prev-next"></div>')


GUIDE = "https://docs.aws.amazon.com/bedrock/latest/userguide/"
UNREQUIRED = ("<p>The Converse, Invoke, and Chat Completions APIs don&#39;t require a project resource. For more "
              'information, see <a href="./projects.html">Projects</a>.</p>')
TOPICS = ('<div class="highlights"><ul><li><p><a href="./inference-api.html">Inference using Invoke API</a></p></li>'
          '<li><p><a href="./conversation-inference.html">Inference using Converse API</a></p></li>'
          '<li><p><a href="./inference-responses-api.html">Responses API</a></p></li>'
          '<li><p><a href="./inference-chat-completions.html">Chat Completions API</a></p></li></ul></div>')


def link(operation: str) -> str:
    return (f'<a href="https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_{operation}.html">'
            f"{operation}</a>")


INVOKE_API = page('<p>The Invoke API is available on the <code class="code">bedrock-runtime</code> endpoint only. '
                  'Amazon Bedrock offers the following API operations for carrying out model inference with the '
                  'Invoke API:</p><div class="itemizedlist">\n <ul class="itemizedlist"><li class="listitem"><p>'
                  f'{link("InvokeModel")} \u2013 Submit a prompt. To generate streaming responses, use '
                  f'{link("InvokeModelWithResponseStream")}.</p></li><li class="listitem"><p>'
                  f'{link("InvokeModelWithBidirectionalStream")} \u2013 </p></li></ul></div>'
                  f'<p>Restrictions apply to the following operations: {link("Converse")}.</p>')
CONVERSE_API = page(f'<p>To use the Converse API, you use the {link("Converse")} or {link("ConverseStream")} (for '
                    'streaming\n responses) operations to send messages to a model. It is possible to use the existing '
                    f'base inference operations ({link("InvokeModel")}) for conversation applications.</p>')
CHAT_API = page("<p>The OpenAI Chat Completions API generates conversational responses using Amazon Bedrock "
                "models.</p>")


IDENTIFIED = ("To get information about an inference profile, send a GetInferenceProfile request with an Amazon "
              "Bedrock control plane endpoint and specify the Amazon Resource Name (ARN) or ID of the inference "
              "profile in the inferenceProfileIdentifier field.")
LISTS = ('<p>To list information about the inference profiles that you can use, send a <a href="https://docs.aws.'
         'amazon.com/bedrock/latest/APIReference/API_ListInferenceProfiles.html">ListInferenceProfiles</a> request '
         'with an <a href="https://docs.aws.amazon.com/general/latest/gr/bedrock.html#br-cp">Amazon Bedrock control '
         'plane endpoint</a>. You can specify the following optional parameters:</p>')


def view(sentence: str = IDENTIFIED) -> str:
    """The guide's page on viewing an inference profile, in its markup, giving the sentence."""
    marked = (sentence.replace("GetInferenceProfile", '<a href="https://docs.aws.amazon.com/bedrock/latest/'
                                                      'APIReference/API_GetInferenceProfile.html">GetInferenceProfile'
                                                      '</a>')
              .replace("inferenceProfileIdentifier", '<code class="code">inferenceProfileIdentifier</code>'))
    return page(f"<p>{marked}</p>", LISTS)


def code(text: str) -> str:
    """The text with each key, ARN and field the guide sets as code so set."""
    for word in ("bedrock:InferenceProfileArn", "aws:RequestedRegion", "inference-profile ", "Resource", "Condition",
                 "application-inference-profile", "arn:aws:bedrock:REGION:ACCOUNT:inference-profile/global.MODEL-NAME",
                 "arn:aws:bedrock:REGION::foundation-model/MODEL-NAME", "arn:aws:bedrock:::foundation-model/MODEL-NAME",
                 "arn:aws:bedrock:::foundation-model/...", " unspecified"):
        text = text.replace(word, f'<code class="code">{word.strip()}</code>{" " if word.endswith(" ") else ""}')
    return text


KIND = ("Cross Region (system-defined) inference profiles \u2013 Inference profiles that are predefined in Amazon "
        "Bedrock and include multiple Regions to which requests for a model can be routed.")
PREFIXED = ("System-defined inference profiles begin with inference-profile and application inference profiles begin "
            "with application-inference-profile.")
ASSOCIATED = ("When you specify an inference profile in the Resource field in the first statement, you must also "
              "specify the foundation model in each Region associated with it.")
RESTRICTED = ("To restrict user access such that they can invoke a foundation model only through an inference profile, "
              "add a Condition field and use the bedrock:InferenceProfileArn condition key.")
KEYED = ("The bedrock:InferenceProfileArn condition key is populated for the foundation model resource evaluations, "
         "but not for the inference profile resource evaluation.")
SOURCED = ("The inference profile resource evaluation carries the source Region and doesn't include "
           "bedrock:InferenceProfileArn.")
GEOGRAPHIC = ("When a request uses a Geographic cross-Region inference profile, Amazon Bedrock evaluates authorization "
              "for the inference profile resource, the foundation model in the source Region, and the foundation model "
              "in each candidate destination Region.")
GLOBAL = ("When a request uses a Global cross-Region inference profile, Amazon Bedrock evaluates authorization for the "
          "inference profile resource, the foundation model in the source Region, and the Region-agnostic global "
          "foundation model ARN arn:aws:bedrock:::foundation-model/..., for which aws:RequestedRegion is unspecified.")
CARRIED = ("Because the foundation model resource evaluations carry the destination Regions, you can use "
           "bedrock:InferenceProfileArn in a Region-deny SCP to exempt cross-Region routing without adding those "
           "destination Regions to the Region allowlist for other services and actions.")
CARRIED_GLOBAL = ("Because the global foundation model resource evaluation carries unspecified, you can use "
                  "bedrock:InferenceProfileArn in a Region-deny SCP to exempt cross-Region routing without adding "
                  "unspecified to the Region allowlist for other services and actions.")
SET = ("For this evaluation, the service sets aws:RequestedRegion to unspecified rather than the actual destination "
       "AWS Region.")
LISTED = "The foundation model in all destination Regions listed in the geographic profile"
PATTERNS = ("The Regional inference profile ARN follows the pattern arn:aws:bedrock:REGION:ACCOUNT:inference-profile/"
            "global.MODEL-NAME. Use this ARN to grant access to the global inference profile in the source AWS Region.",
            "The Regional FM uses arn:aws:bedrock:REGION::foundation-model/MODEL-NAME. Use this ARN to grant access to "
            "the FM in the source AWS Region.",
            "The global FM requires arn:aws:bedrock:::foundation-model/MODEL-NAME. Use this ARN to grant access to the "
            "FM in different global AWS Regions.")


def note(*paragraphs: str) -> str:
    return ('<div class="awsdocs-note"><div class="awsdocs-note-title"><div class="awsdocs-block-title">Note</div>'
            '</div><div class="awsdocs-note-text">' + "".join(f"<p>{code(text)}</p>" for text in paragraphs)
            + "</div></div>")


def items(*paragraphs: str) -> str:
    return ('<div class="itemizedlist"><ul class="itemizedlist">'
            + "".join(f'<li class="listitem"><p>{code(text)}</p></li>' for text in paragraphs) + "</ul></div>")


PROFILES = page("<p>Cross-Region inference \u2013 Use an inference profile that includes multiple AWS Regions.</p>"
                "<p>Amazon Bedrock offers the following types of inference profiles:</p>"
                + items(KIND.replace("Cross Region (system-defined) inference profiles",
                                     "<b>Cross Region (system-defined) inference profiles</b>"),
                        "<b>Application inference profiles</b> \u2013 Inference profiles that a user creates to track "
                        "costs and model usage."))
PREREQUISITES = page(f"<p>To restrict the role's access to specific inference profiles, modify the list. {code(PREFIXED)}"
                     "</p>" + note(ASSOCIATED) + items(RESTRICTED + " Specify the inference profile that you want to "
                                                       "filter access on."))
GEOGRAPHIC_PAGE = page(items("The foundation model in the source Region", LISTED), note(
    f"{GEOGRAPHIC} {KEYED}", f"{CARRIED} This exemption can't bypass the Region restriction on the originating call. "
                             f"{SOURCED}"))
GLOBAL_PAGE = page(items(*PATTERNS), "<p>The global FM ARN has no AWS Region or account specified.</p>",
                   f"<p>{code(SET)} Therefore, a condition can deny global CRIS.</p>", note(
                       f"{GLOBAL} {KEYED}", f"{CARRIED_GLOBAL} This exemption can't bypass the Region restriction on "
                                            f"the originating call. {SOURCED}"))


def braced(arn: str) -> str:
    """An ARN as a model page sets it: as code, each placeholder's opening brace in a span of its own."""
    return '<code class="code">' + arn.replace("{", "<span>{</span>") + "</code>"


def model_note(*paragraphs: str) -> str:
    return ('<div class="awsdocs-note"><div class="awsdocs-note-title"><div class="awsdocs-block-title">Note</div>'
            '</div><div class="awsdocs-note-text">' + "".join(paragraphs) + "</div></div>")


PROJECT = "arn:aws:bedrock:{region}:{account-id}:project/default"
GOV_PROJECT = "arn:aws-us-gov:bedrock:{region}:{account-id}:project/default"
ALSO_NEEDS = ("On bedrock-runtime, name a cross-Region inference profile as the model \u2014 us.openai.gpt-5.5 or "
              "global.openai.gpt-5.5. This model is not available for in-Region inference on that endpoint. Your IAM "
              f"identity also needs bedrock:InvokeModel on your account's default project ({PROJECT}) in addition to "
              "the inference profile.")
ALSO_NEEDS_GOV = ("On bedrock-runtime, name a cross-Region inference profile as the model \u2014 us.openai.gpt-5.4 or "
                  "global.openai.gpt-5.4 (in the AWS GovCloud (US) Regions, us-gov.openai.gpt-5.4). This model is "
                  "not available for in-Region inference on that endpoint. Your IAM identity also needs "
                  f"bedrock:InvokeModel on your account's default project ({PROJECT}, or {GOV_PROJECT} in the AWS "
                  "GovCloud (US) Regions) in addition to the inference profile.")
BOTH = ("On bedrock-runtime, use a cross-Region inference profile as the model: us.openai.gpt-6-sol or "
        "global.openai.gpt-6-sol. This model does not support in-Region calls on this endpoint. Your IAM identity "
        "needs bedrock:InvokeModel permission for both resources: The inference profile. Your AWS account's default "
        f"project: {PROJECT}.")


# The notes as the model pages set them.
ALSO_NEEDS_NOTE = model_note(
    '<p>On <code class="code">bedrock-runtime</code>, name a cross-Region inference profile as the model \u2014 '
    '<code class="code">us.openai.gpt-5.5</code> or <code class="code">global.openai.gpt-5.5</code>. This model is not '
    'available for in-Region inference on that endpoint. Your IAM identity also needs <code class="code">'
    f'bedrock:InvokeModel</code> on your account&#39;s default project ({braced(PROJECT)}) in addition to the '
    'inference profile.</p>')
ALSO_NEEDS_GOV_NOTE = model_note(
    '<p>On <code class="code">bedrock-runtime</code>, name a cross-Region inference profile as the model \u2014 '
    '<code class="code">us.openai.gpt-5.4</code> or <code class="code">global.openai.gpt-5.4</code> (in the AWS '
    'GovCloud (US) Regions, <code class="code">us-gov.openai.gpt-5.4</code>). This model is not available for '
    'in-Region inference on that endpoint. Your IAM identity also needs <code class="code">bedrock:InvokeModel</code> '
    f'on your account&#39;s default project ({braced(PROJECT)}, or {braced(GOV_PROJECT)} in the AWS GovCloud (US) '
    'Regions) in addition to the inference profile.</p>')
BOTH_NOTE = model_note(
    '<p>On <code class="code">bedrock-runtime</code>, use a cross-Region inference profile as the model: '
    '<code class="code">us.openai.gpt-6-sol</code> or <code class="code">global.openai.gpt-6-sol</code>. This model '
    'does not support in-Region calls on this endpoint.</p><p>Your IAM identity needs <code class="code">'
    'bedrock:InvokeModel</code> permission for both resources:</p><div class="itemizedlist">\n   <ul '
    'class="itemizedlist"><li class="listitem"><p>The inference profile.</p></li><li class="listitem"><p>Your AWS '
    f'account&#39;s default project: {braced(PROJECT)}.</p></li></ul></div>')


MODELS = f.GUIDE_ROOT + "model-card-openai-gpt-"


def toc(*hrefs: str) -> str:
    """The user guide's table of contents, listing each page of `hrefs` among its models, and its page on inference."""
    return json.dumps({"contents": [{"title": "Amazon Bedrock models", "contents": [
        {"title": "OpenAI", "contents": [{"title": href, "href": href} for href in hrefs]}]},
        {"title": "Inference", "href": "inference.html"}]})


def model_pages(**notes: str) -> dict[str, str]:
    """The table of contents and a model page of each name in `notes` giving the note, and another of its own."""
    found = {f.TOC_PAGE: toc(*(f"model-card-openai-gpt-{name}.html" for name in notes))}
    for name, note_ in notes.items():
        found[f"{MODELS}{name}.html"] = page("<p>Projects (default project only)</p>", note_,
                                             model_note("<p>Prompt caching is not supported.</p>"))
    return found


def pages(converse: str, guide: str = page(UNREQUIRED, TOPICS), **others) -> dict[str, str]:
    """Converse's page, and each other runtime operation's, saying nothing of its permissions unless given, the user
    guide's page on inference, saying the Converse, Invoke and Chat Completions APIs need no project unless given, and
    its API pages, its page on viewing an inference profile, naming GetInferenceProfile's member unless given, its
    pages on inference profiles, saying what a request using one is checked on unless given, and its table of
    contents with its model pages, GPT-5.5's saying what a request naming its profiles also needs, unless given."""
    return {**others.get("models", model_pages(**{"55": ALSO_NEEDS_NOTE, "6-1-sol": ""})),
            "Converse": converse, "InvokeModel": others.get("InvokeModel", page()),
            "InvokeModelWithBidirectionalStream": others.get("InvokeModelWithBidirectionalStream", page()),
            "ConverseStream": page(), "InvokeModelWithResponseStream": page(),
            f"{GUIDE}inference.html": guide, f"{GUIDE}inference-api.html": others.get("invoke", INVOKE_API),
            f"{GUIDE}conversation-inference.html": others.get("converse_api", CONVERSE_API),
            f"{GUIDE}inference-chat-completions.html": others.get("chat", CHAT_API),
            f"{GUIDE}inference-profiles-view.html": others.get("view", view()),
            f.PROFILES_PAGE: others.get("profiles", PROFILES),
            f.PREREQUISITES_PAGE: others.get("prerequisites", PREREQUISITES),
            f.GEOGRAPHIC_PAGE: others.get("geographic", GEOGRAPHIC_PAGE), f.GLOBAL_PAGE: others.get("global_", GLOBAL_PAGE)}


def test_the_model_pages_are_the_ones_the_table_of_contents_lists_in_its_order_each_once():
    listed = json.dumps({"contents": [{"title": "Models", "href": "models.html", "contents": [
        {"title": "GPT-5.5", "href": "model-card-openai-gpt-55.html"},
        {"title": "Grok 4.7", "href": "model-card-xai-grok-4-7.html"}]},
        {"title": "Again", "href": "model-card-openai-gpt-55.html"}, {"title": "Inference", "href": "inference.html"}]})
    assert f.model_pages(listed) == [f"{MODELS}55.html", f"{f.GUIDE_ROOT}model-card-xai-grok-4-7.html"]


def test_each_model_pages_note_on_what_a_request_naming_its_profiles_also_needs_is_read_with_its_parts():
    models = model_pages(**{"55": ALSO_NEEDS_NOTE, "54": ALSO_NEEDS_GOV_NOTE, "6-sol": BOTH_NOTE, "6-1-sol": ""})
    built = f.build(REFERENCE, pages(page(REQUIRES), models=models))
    said = {"endpoint": "bedrock-runtime", "action": "bedrock:InvokeModel", "project": PROJECT}
    assert built["needed"] == [
        {"page": f"{MODELS}55.html", "sentence": ALSO_NEEDS, "profile": "us.openai.gpt-5.5",
         "other": "global.openai.gpt-5.5", **said},
        {"page": f"{MODELS}54.html", "sentence": ALSO_NEEDS_GOV, "profile": "us.openai.gpt-5.4",
         "other": "global.openai.gpt-5.4", "govProfile": "us-gov.openai.gpt-5.4", "govProject": GOV_PROJECT, **said},
        {"page": f"{MODELS}6-sol.html", "sentence": BOTH, "profile": "us.openai.gpt-6-sol",
         "other": "global.openai.gpt-6-sol", **said}]
    # The pages giving a note are recorded after the table of contents, a page giving none is not.
    assert built["_source"]["pages"][-4:] == [f.TOC_PAGE, f"{MODELS}55.html", f"{MODELS}54.html",
                                              f"{MODELS}6-sol.html"]
    # The generator reads each note again in the same wording.
    for row in built["needed"]:
        assert f.SENTENCES["needed"](row["sentence"]) == {key: value for key, value in row.items()
                                                         if key not in f.ROW_KEYS}


def test_a_reworded_or_removed_note_on_what_a_profile_also_needs_or_an_unread_page_is_refused():
    reworded = model_pages(**{"55": ALSO_NEEDS_NOTE.replace("also needs", "requires")})
    with pytest.raises(ValueError, match="model-card-openai-gpt-55.html says .* in no wording it used"):
        f.build(REFERENCE, pages(page(REQUIRES), models=reworded))
    # A note naming no IAM identity is still one on permissions, by the action or the project it names.
    for old, new in (("Your IAM identity also needs", "Your role also needs"),
                     ("default project (", "project (")):
        with pytest.raises(ValueError, match="model-card-openai-gpt-55.html says .* in no wording it used"):
            f.build(REFERENCE, pages(page(REQUIRES), models=model_pages(**{"55": ALSO_NEEDS_NOTE.replace(old, new)})))
    with pytest.raises(ValueError, match="no model page .* gives a note"):
        f.build(REFERENCE, pages(page(REQUIRES), models=model_pages(**{"6-1-sol": ""})))
    unread = model_pages(**{"55": ALSO_NEEDS_NOTE})
    del unread[f"{MODELS}55.html"]
    with pytest.raises(ValueError, match="model-card-openai-gpt-55.html was not read"):
        f.build(REFERENCE, pages(page(REQUIRES), models=unread))
    with pytest.raises(ValueError, match="toc-contents.json was not read"):
        f.read_needed({})


def test_a_note_one_page_no_longer_gives_is_dropped_as_aws_no_longer_says_it_and_reported_as_a_change():
    both = model_pages(**{"55": ALSO_NEEDS_NOTE, "54": ALSO_NEEDS_GOV_NOTE})
    vendored = f.build(REFERENCE, pages(page(REQUIRES), models=both))
    one = model_pages(**{"55": ALSO_NEEDS_NOTE, "54": ""})
    assert [row["page"] for row in f.build(REFERENCE, pages(page(REQUIRES), models=one))["needed"]] \
        == [f"{MODELS}55.html"]
    assert f.stale(vendored, REFERENCE, pages(page(REQUIRES), models=one))


def test_the_file_is_stale_when_a_model_pages_note_says_something_else():
    vendored = f.build(REFERENCE, pages(page(REQUIRES)))
    assert not f.stale(vendored, REFERENCE, pages(page(REQUIRES)))
    assert f.stale(vendored, REFERENCE, pages(page(REQUIRES), models=model_pages(
        **{"55": ALSO_NEEDS_NOTE.replace("gpt-5.5</code> or", "gpt-5.5-pro</code> or")})))


def test_the_action_an_operation_requires_is_read_with_its_sentence():
    built = f.build(REFERENCE, pages(page(REQUIRES, DENY)))
    assert built["required"] == [{
        "operation": "Converse",
        "sentence": "This operation requires permission for the bedrock:InvokeModel action on both the inference "
                    "target and the project.",
        "action": "bedrock:InvokeModel"}]
    assert f.operations(REFERENCE) == ["Converse"]


def test_what_a_request_leaving_a_member_out_acts_on_is_read_with_its_sentence():
    built = f.build(REFERENCE, pages(page(REQUIRES, DENY)))
    assert built["omitted"] == [{
        "operation": "Converse",
        "sentence": "If you omit projectIdentifier or specify default, this includes permission on the default "
                    "project for your account.",
        "member": "projectIdentifier", "value": "default", "type": "project"}]
    # A page saying it nowhere gives nothing, and one moving it into a paragraph of its own, with no requirement
    # before it, gives it still.
    alone = ('<p>This operation requires permission for the <code class="code">bedrock:InvokeModel</code> '
             'action.</p>')
    assert f.read_omitted("Converse", page(alone)) == []
    moved = ('<p>If you omit <code class="code">projectIdentifier</code> or specify <code class="code">default</code>, '
             'this includes permission on the default project for your account.</p>')
    assert f.read_omitted("Converse", page(alone, moved)) == built["omitted"]
    assert f.read_omitted("Converse", page(moved)) == built["omitted"]
    # A sentence on a member left out in another wording is refused in any paragraph, rather than left unread.
    with pytest.raises(ValueError, match="leaving a member out acts on in no wording it used"):
        f.read_omitted("Converse", page(alone, "<p>If you omit modelId, nothing is sent.</p>"))


def test_a_reworded_sentence_on_a_member_left_out_is_refused():
    with pytest.raises(ValueError, match="leaving a member out acts on in no wording it used"):
        f.build(REFERENCE, pages(page(REQUIRES.replace("this includes permission on",
                                                             "you need permission on"))))


def test_the_member_naming_what_inference_actions_deny_is_read_with_its_sentence():
    built = f.build(REFERENCE, pages(page(REQUIRES, DENY)))
    assert built["specified"] == [{
        "operation": "Converse",
        "sentence": "To deny all inference access to resources that you specify in the modelId field, you need to "
                    "deny access to the bedrock:InvokeModel and bedrock:InvokeModelWithResponseStream actions.",
        "member": "modelId", "actions": ["bedrock:InvokeModel", "bedrock:InvokeModelWithResponseStream"]}]
    assert f.read_specified("Converse", page(REQUIRES)) == []
    with pytest.raises(ValueError, match="naming what inference actions deny in no wording it used"):
        f.read_specified("Converse", page(DENY.replace("resources that you specify in", "resources named by")))


def test_a_sentence_naming_no_target_is_read_too():
    said = page('<p>This operation requires permission for the <code class="code">bedrock:InvokeModel</code> '
                'action.</p>')
    assert f.read_required("Converse", said)["action"] == "bedrock:InvokeModel"


def test_a_page_whose_layout_or_wording_changed_is_refused():
    # A sentence AWS rewords is refused rather than leaving the operation checked as an action AWS does not publish.
    with pytest.raises(ValueError, match="in no wording it used"):
        f.build(REFERENCE, pages(page(REQUIRES.replace("requires permission for the",
                                                             "requires the permission"))))
    # A page saying it nowhere, or twice, is refused too.
    with pytest.raises(ValueError, match="gives 0 sentences"):
        f.build(REFERENCE, pages(page(DENY)))
    with pytest.raises(ValueError, match="gives 2 sentences"):
        f.build(REFERENCE, pages(page(REQUIRES, REQUIRES)))


def test_the_file_is_stale_when_the_reference_or_a_page_says_something_else():
    said = pages(page(REQUIRES))
    vendored = f.build(REFERENCE, said)
    assert not f.stale(vendored, REFERENCE, said)
    assert f.stale(vendored, REFERENCE, pages(page(REQUIRES.replace("bedrock:InvokeModel", "bedrock:InvokeTool"))))
    assert f.stale(vendored, REFERENCE, pages(page(REQUIRES), InvokeModel=page(REQUIRES, DENY)))


def test_every_runtime_operations_page_gives_what_leaving_a_member_out_and_its_model_act_on():
    # InvokeModel is authorized as its own action, so its page gives no required action, but it says what a request
    # leaving its project out acts on and which member names its model as Converse's does; a page saying neither,
    # as the other operations' here, gives nothing.
    built = f.build(REFERENCE, pages(page(REQUIRES, DENY), InvokeModel=page(REQUIRES, DENY)))
    assert [row["operation"] for row in built["required"]] == ["Converse"]
    assert [row["operation"] for row in built["omitted"]] == ["Converse", "InvokeModel"]
    assert [row["operation"] for row in built["specified"]] == ["Converse", "InvokeModel"]
    assert f.runtime_operations(REFERENCE) == ["Converse", "ConverseStream", "InvokeModel",
                                               "InvokeModelWithBidirectionalStream", "InvokeModelWithResponseStream"]
    assert f.API_PAGE.format(operation="InvokeModel") in built["_source"]["pages"]
    # A reworded sentence on any of them is refused, as on Converse's.
    with pytest.raises(ValueError, match="leaving a member out acts on in no wording it used"):
        f.build(REFERENCE, pages(page(REQUIRES), InvokeModel=page(REQUIRES.replace("this includes permission on",
                                                                                   "you need permission on"))))


def test_the_operations_of_each_api_the_user_guide_says_needs_no_project_are_read_with_its_sentence():
    built = f.build(REFERENCE, pages(page(REQUIRES), ))
    sentence = "The Converse, Invoke, and Chat Completions APIs don't require a project resource."
    said = {"sentence": sentence, "apis": ["Converse", "Invoke", "Chat Completions"], "type": "project"}
    # Converse's page names its operations in a sentence, the Invoke API's in the list after its paragraph, links
    # elsewhere on either page aside, and Chat Completions' page links no operation of the client.
    assert built["unrequired"] == [
        {"operation": "Converse", "api": "Converse", **said},
        {"operation": "ConverseStream", "api": "Converse", **said},
        {"operation": "InvokeModel", "api": "Invoke", **said},
        {"operation": "InvokeModelWithResponseStream", "api": "Invoke", **said},
        {"operation": "InvokeModelWithBidirectionalStream", "api": "Invoke", **said}]
    assert f.unrequired(sentence) == {"apis": said["apis"], "type": "project"}
    assert built["_source"]["pages"][-11:] == [f.GUIDE_PAGE, f"{GUIDE}conversation-inference.html",
                                               f"{GUIDE}inference-api.html", f"{GUIDE}inference-chat-completions.html",
                                               f.VIEW_PAGE, *f.PROFILE_PAGES, f.TOC_PAGE, f"{MODELS}55.html"]


def test_a_reworded_or_removed_guide_sentence_or_api_page_is_refused():
    for reworded in (UNREQUIRED.replace("don&#39;t require a project resource", "don&#39;t require one"),
                     UNREQUIRED.replace("don&#39;t require", "do not require"),
                     "<p>The Converse API doesn&#39;t need a project resource.</p>"):
        with pytest.raises(ValueError, match="gives the inference APIs needing no resource in no wording it used"):
            f.build(REFERENCE, pages(page(REQUIRES), page(reworded, TOPICS)))
    # A guide saying it nowhere, which would check the operations on the default project again.
    with pytest.raises(ValueError, match="gives no sentence saying which inference APIs need no resource"):
        f.build(REFERENCE, pages(page(REQUIRES), page(TOPICS)))
    # An API the guide links no page for, or two.
    with pytest.raises(ValueError, match="links 0 pages for the Invoke API"):
        f.build(REFERENCE, pages(page(REQUIRES), page(UNREQUIRED, TOPICS.replace("Invoke API", "Invoke"))))
    # An API page linking operations of the client but naming them in neither wording.
    with pytest.raises(ValueError, match="links Converse, ConverseStream, InvokeModel but names the operations of the "
                                         "Converse API in no wording it used"):
        f.build(REFERENCE, pages(page(REQUIRES), converse_api=CONVERSE_API.replace("To use the", "With the")))
    # A list naming an operation the client does not have.
    with pytest.raises(ValueError, match="not once operations of the bedrock-runtime client"):
        f.build(REFERENCE, pages(page(REQUIRES), invoke=INVOKE_API.replace("API_runtime_InvokeModelWithBidirectional",
                                                                       "API_runtime_InvokeNothing")))


def test_the_file_is_stale_when_the_guide_says_something_else():
    vendored = f.build(REFERENCE, pages(page(REQUIRES), ))
    assert not f.stale(vendored, REFERENCE, pages(page(REQUIRES), ))
    assert f.stale(vendored, REFERENCE, pages(page(REQUIRES), page(UNREQUIRED.replace("Converse, Invoke, and Chat",
                                                                                       "Converse and Chat"), TOPICS)))
    assert f.stale(vendored, REFERENCE, pages(page(REQUIRES), converse_api=CONVERSE_API.replace(
        f' or {link("ConverseStream")} (for streaming\n responses)', "")))


def test_the_member_a_control_plane_request_names_what_it_reads_in_is_read_with_its_sentence():
    built = f.build(REFERENCE, pages(page(REQUIRES)))
    # The paragraph after it, on ListInferenceProfiles, names no member and is not read.
    assert built["identified"] == [{"operation": "GetInferenceProfile", "sentence": IDENTIFIED,
                                    "member": "inferenceProfileIdentifier"}]
    assert f.identified(IDENTIFIED) == {"operation": "GetInferenceProfile", "member": "inferenceProfileIdentifier"}


def test_a_reworded_or_removed_view_sentence_or_one_naming_an_unknown_operation_is_refused():
    with pytest.raises(ValueError, match="gives the member a request names what it acts on in in no wording it used"):
        f.build(REFERENCE, pages(page(REQUIRES), view=view(IDENTIFIED.replace("Amazon Resource Name (ARN) or ID",
                                                                              "ID"))))
    with pytest.raises(ValueError, match="names GetNothing, not an operation of the bedrock client"):
        f.build(REFERENCE, pages(page(REQUIRES), view=view(IDENTIFIED.replace("GetInferenceProfile", "GetNothing"))))
    # A page saying it nowhere, which would leave the operation checked on no profile again.
    with pytest.raises(ValueError, match="gives no sentence saying which member a request names what it acts on in"):
        f.build(REFERENCE, pages(page(REQUIRES), view=page(LISTS)))


def test_the_file_is_stale_when_the_view_page_names_another_member():
    vendored = f.build(REFERENCE, pages(page(REQUIRES)))
    assert not f.stale(vendored, REFERENCE, pages(page(REQUIRES)))
    assert f.stale(vendored, REFERENCE, pages(page(REQUIRES), view=view(IDENTIFIED.replace(
        "inferenceProfileIdentifier", "profileIdentifier"))))


def test_the_sentences_on_inference_profiles_are_read_with_their_pages_and_parts():
    built = f.build(REFERENCE, pages(page(REQUIRES)))
    # The profiles page's line on cross-Region inference itself, naming no kind of profile, is not read.
    assert built["kinds"] == [{"page": f.PROFILES_PAGE, "sentence": KIND, "kind": "system-defined"}]
    assert built["prefixes"] == [{"page": f.PREREQUISITES_PAGE, "sentence": PREFIXED, "first": "System-defined",
                                  "firstType": "inference-profile", "second": "application",
                                  "secondType": "application-inference-profile"}]
    assert [row["reached"] for row in built["associated"] + built["restricted"]] == ["foundation model"] * 2
    assert built["evaluated"] == [
        {"page": f.GEOGRAPHIC_PAGE, "sentence": GEOGRAPHIC, "profile": "Geographic", "source": "foundation model",
         "destination": "foundation model"},
        {"page": f.GLOBAL_PAGE, "sentence": GLOBAL, "profile": "Global", "source": "foundation model",
         "agnostic": "foundation model", "arn": "arn:aws:bedrock:::foundation-model/...", "key": "aws:RequestedRegion",
         "value": "unspecified"}]
    assert [row["page"] for row in built["keyed"] + built["sourced"]] == [f.GEOGRAPHIC_PAGE, f.GLOBAL_PAGE] * 2
    assert [{key: row.get(key) for key in ("reached", "regions", "value")} for row in built["carried"]] == [
        {"reached": "foundation model", "regions": "destination", "value": None},
        {"reached": "global foundation model", "regions": None, "value": "unspecified"}]
    assert built["set"] == [{"page": f.GLOBAL_PAGE, "sentence": SET, "key": "aws:RequestedRegion",
                             "value": "unspecified", "region": "destination"}]
    assert built["listed"] == [{"page": f.GEOGRAPHIC_PAGE, "sentence": LISTED, "reached": "foundation model",
                                "profile": "geographic"}]
    assert [(row["arn"], row["granted"], row["where"]) for row in built["patterns"]] == [
        ("arn:aws:bedrock:REGION:ACCOUNT:inference-profile/global.MODEL-NAME", "global inference profile",
         "the source AWS Region"),
        ("arn:aws:bedrock:REGION::foundation-model/MODEL-NAME", "FM", "the source AWS Region"),
        ("arn:aws:bedrock:::foundation-model/MODEL-NAME", "FM", "different global AWS Regions")]
    # The generators read each sentence again in the same wording.
    for kind in f.PROFILE_SENTENCES:
        for row in built[kind]:
            assert f.SENTENCES[kind](row["sentence"]) == {key: value for key, value in row.items()
                                                         if key not in f.ROW_KEYS}


def test_a_reworded_or_removed_sentence_on_inference_profiles_is_refused():
    with pytest.raises(ValueError, match="which gives which evaluations a key is given in in no wording it used"):
        f.build(REFERENCE, pages(page(REQUIRES), geographic=GEOGRAPHIC_PAGE.replace("is populated for", "is set for")))
    with pytest.raises(ValueError, match="which gives what a request using the profile is evaluated on in no wording"):
        f.build(REFERENCE, pages(page(REQUIRES), global_=GLOBAL_PAGE.replace("Region-agnostic global",
                                                                             "Region-agnostic")))
    with pytest.raises(ValueError, match="gives no sentence saying the key a model's evaluation carries its "
                                         "destination Region in"):
        f.build(REFERENCE, pages(page(REQUIRES), global_=GLOBAL_PAGE.replace("For this evaluation, the service sets",
                                                                             "For this evaluation, AWS uses")))
    with pytest.raises(ValueError, match="which gives the ARN of the profile or of a model it reaches in no wording"):
        f.build(REFERENCE, pages(page(REQUIRES), global_=GLOBAL_PAGE.replace("in different global AWS Regions",
                                                                             "in every AWS Region")))
    with pytest.raises(ValueError, match="gives no sentence saying which kind the cross-Region inference profiles"):
        f.build(REFERENCE, pages(page(REQUIRES), profiles=page("<p>Amazon Bedrock offers inference profiles.</p>")))
    with pytest.raises(ValueError, match="was not read"):
        f.read_profile_sentences("set", {})


def test_the_file_is_stale_when_a_page_on_inference_profiles_says_something_else():
    vendored = f.build(REFERENCE, pages(page(REQUIRES)))
    assert not f.stale(vendored, REFERENCE, pages(page(REQUIRES)))
    assert f.stale(vendored, REFERENCE, pages(page(REQUIRES), prerequisites=PREREQUISITES.replace(
        "the foundation model in each Region", "the model in each Region")))
    assert f.stale(vendored, REFERENCE, pages(page(REQUIRES), global_=GLOBAL_PAGE.replace(
        "global.MODEL-NAME", "worldwide.MODEL-NAME")))
