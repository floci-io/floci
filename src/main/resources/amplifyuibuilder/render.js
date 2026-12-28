// Renders the schemas of one StartCodegenJob with the generator AWS publishes.
// node render.js <input.json> <result.json>
const fs = require('fs');
const ui = require('@aws-amplify/codegen-ui-react');

const [, , inputFile, resultFile] = process.argv;
const input = JSON.parse(fs.readFileSync(inputFile, 'utf8'));
const { react = {} } = input.renderConfig;

const SCRIPTS = { js: ui.ScriptKind.JS, jsx: ui.ScriptKind.JSX, tsx: ui.ScriptKind.TSX };
const TARGETS = { es2015: ui.ScriptTarget.ES2015, es2020: ui.ScriptTarget.ES2020 };
const MODULES = { es2020: ui.ModuleKind.ES2020, esnext: ui.ModuleKind.ESNext };

function apiConfiguration(api) {
  if (!api) return undefined;
  if (api.graphQLConfig) return { dataApi: 'GraphQL', ...api.graphQLConfig };
  return { dataApi: api.dataStoreConfig ? 'DataStore' : 'NoApi' };
}

function given(settings) {
  return Object.fromEntries(Object.entries(settings).filter(([, value]) => value !== undefined));
}

const renderConfig = given({
  script: SCRIPTS[react.script],
  target: TARGETS[react.target],
  module: MODULES[react.module],
  renderTypeDeclarations: react.renderTypeDeclarations,
  inlineSourceMap: react.inlineSourceMap,
  apiConfiguration: apiConfiguration(react.apiConfiguration),
  dependencies: react.dependencies,
});

/** The API names a field's type and what it refers to apart; the generator takes them as one. */
function field(sent) {
  const { dataType, dataTypeValue, ...rest } = sent;
  const reference = { Enum: 'enum', Model: 'model', NonModel: 'nonModel' }[dataType];
  return { ...rest, dataType: reference ? { [reference]: dataTypeValue } : dataType };
}

function withFields(entries) {
  return Object.fromEntries(Object.entries(entries).map(([name, entry]) => [name, {
    ...entry,
    fields: Object.fromEntries(Object.entries(entry.fields).map(([key, value]) => [key, field(value)])),
  }]));
}

function dataSchema(sent) {
  return sent && { ...sent, models: withFields(sent.models), nonModels: withFields(sent.nonModels) };
}

const schema = dataSchema(input.genericDataSchema);

/** The API reads a value without children back with an empty list, which the generator would render in its place. */
function themeValues(values) {
  return values.map(({ key, value: { children, ...rest } }) => ({
    key,
    value: children?.length ? { ...rest, children: themeValues(children) } : rest,
  }));
}

function automaticForms() {
  if (!input.autoGenerateForms || !schema) return [];
  const taken = new Set(input.forms.map((form) => form.name));
  return Object.entries(schema.models)
    .filter(([, model]) => !model.isJoinTable)
    .flatMap(([name]) => ['Create', 'Update'].map((action) => ({
      name: `${name}${action}Form`,
      formActionType: action.toLowerCase(),
      dataType: { dataSourceType: 'DataStore', dataTypeName: name },
      fields: {}, sectionalElements: {}, style: {}, cta: {},
    })))
    .filter((form) => !taken.has(form.name));
}

const output = [];
const rendered = [];

function render(schemaName, fileName, renderer) {
  try {
    const instance = renderer();
    const { componentText, declaration } = instance.renderComponent();
    output.push({ schemaName, fileName: instance.fileName, content: componentText });
    if (declaration) {
      output.push({ schemaName, fileName: ui.getDeclarationFilename(instance.fileName), content: declaration });
    }
    return true;
  } catch (e) {
    output.push({ schemaName, fileName, error: e.message });
    return false;
  }
}

const script = renderConfig.script ?? ui.defaultRenderConfig.script;
const extension = ui.scriptKindToFileExtension(script);
const plainExtension = ui.scriptKindToFileExtensionNonReact(script);
for (const theme of input.themes) {
  render(theme.name, `${theme.name}.${plainExtension}`,
    () => new ui.ReactThemeStudioTemplateRenderer({
      ...theme,
      values: themeValues(theme.values),
      ...(theme.overrides && { overrides: themeValues(theme.overrides) }),
    }, renderConfig)) && rendered.push(theme);
}
for (const component of input.components) {
  render(component.name, `${component.name}.${extension}`,
    () => new ui.AmplifyRenderer(component, renderConfig, schema)) && rendered.push(component);
}
for (const form of [...input.forms, ...automaticForms()]) {
  render(form.name, `${form.name}.${extension}`,
    () => new ui.AmplifyFormRenderer(form, schema, renderConfig, input.features)) && rendered.push(form);
}
render('index', `index.${plainExtension}`, () => new ui.ReactIndexStudioTemplateRenderer(rendered, renderConfig));
render('utils', `utils.${plainExtension}`, () => new ui.ReactUtilsStudioTemplateRenderer(
  ['validation', 'formatter', 'fetchByPath', 'processFile'], renderConfig));

const usesStorage = JSON.stringify(input.forms).includes('"StorageField"');
const dependencies = new ui.ReactRequiredDependencyProvider()
  .getRequiredDependencies(usesStorage, { dependencies: react.dependencies ?? {} })
  .map((dependency) => ({
    name: dependency.dependencyName,
    supportedVersion: dependency.supportedSemVerPattern,
    isSemVer: true,
    reason: dependency.reason,
  }));
fs.writeFileSync(resultFile, JSON.stringify({ output, dependencies }));
