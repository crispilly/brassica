// Dialog actions refer to a particular source revision and target revision.
function chooseRecipeVersion(ask) {
    return new Promise(resolve => {
        const modal = document.createElement('dialog');
        modal.style.cssText = 'max-width:min(90vw,30rem);border:0;border-radius:12px;padding:1.4rem';
        const title = document.createElement('strong');
        title.textContent = 'Ältere Version dieses Rezepts gefunden';
        const text = document.createElement('p');
        text.textContent = ask.title + ' · Original #' + ask.id + ' · Version ' + ask.version;
        modal.append(title, text);
        function option(label, value) {
            const button = document.createElement('button');
            button.type = 'button';
            button.textContent = label;
            button.style.cssText = 'display:block;width:100%;margin:.6rem 0;padding:.6rem';
            button.onclick = () => { resolve(value); modal.close(); };
            modal.append(button);
        }
        for (const copy of ask.copies) {
            option('#' + copy.id + ' · Version ' + copy.version + (copy.edited ? ' · eigene Änderungen gehen verloren' : '') +
                ' – Überschreiben', {version:ask.version, target:copy.id, revision:copy.revision});
        }
        option('Als zusätzliche Version speichern', {version:ask.version, additional:true});
        option('Abbrechen', null);
        modal.onclose = () => { modal.remove(); resolve(null); };
        document.body.append(modal);
        modal.showModal();
    });
}

async function importSharedRecipes(path, payload) {
    payload.choices = {};
    for (;;) {
        const response = await fetch(path, {method:'POST', headers:{'Content-Type':'application/json','Accept':'application/json'},
            body:JSON.stringify(payload)});
        if (!response.ok) return response;
        const {ask} = await response.clone().json();
        if (!ask) return response;
        const choice = await chooseRecipeVersion(ask);
        if (!choice) return null;
        payload.choices[ask.id] = choice;
    }
}
