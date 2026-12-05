import { BatchTranslator, TranslatorBacking } from './translator.js';

const options = {
    registryUrl: new URL('./models.json', import.meta.url).href,
    pivotLanguage: 'en',
    workers: 1,
    batchSize: 1,
};
const onError = () => AppTranslation.failed();
// Worker initialization receives a structured clone of backing.options. Keep callbacks on the page.
const backing = new TranslatorBacking(options);
backing.onerror = onError;
const translator = new BatchTranslator({...options, onerror: onError}, backing);

window.translateForApp = async (id, from, text) => {
    try {
        const result = await translator.translate({from, to: 'zh', text, html: false});
        AppTranslation.result(id, result.target.text);
    } catch (error) {
        AppTranslation.result(id, '');
    }
};

AppTranslation.ready();
