<script setup>
import { ref, reactive, computed, watch } from 'vue';
import { useQuasar } from 'quasar';
import { useAnalysisStore } from '@/main/vue/stores/analysis';
import { useRouter } from 'vue-router';

const $q = useQuasar();
const analysisStore = useAnalysisStore();
const router = useRouter();

// Local Form State
const countFile = ref(null);
const groups = ref([
    { name: 'control', samples: 'H3_control, H5_control, H12_control' },
    { name: 'Ser', samples: 'H3_Ser, H5_Ser, H12_Ser' }
]);

// Analysis options the user can choose (defaults = standard DESeq2 workflow)
const DEFAULT_OPTIONS = {
    organism: 'human',
    padjThreshold: 0.05,
    log2fcThreshold: 1,
    minCount: 10,
    heatmapTopN: 50,
    heatmapScaling: 'zscore'
};
const options = reactive({ ...DEFAULT_OPTIONS });

const organismOptions = [
    { label: 'Mensch (Homo sapiens)', value: 'human' },
    { label: 'Maus (Mus musculus)', value: 'mouse' },
    { label: 'Andere / keine Gen-Symbole', value: 'none' }
];
const scalingOptions = [
    { label: 'Z-Score (zentriert und skaliert)', value: 'zscore' },
    { label: 'Nur zentriert (log2-Abweichung vom Mittelwert)', value: 'center' }
];

function resetOptions() {
    Object.assign(options, DEFAULT_OPTIONS);
}

// Methods to add/remove groups
function addGroup() {
    groups.value.push({ name: '', samples: '' });
}

function removeGroup(index) {
    if (groups.value.length > 2) {
        groups.value.splice(index, 1);
    } else {
        $q.notify({ type: 'warning', message: 'Sie benötigen mindestens 2 Gruppen.' });
    }
}

// ---------------------------------------------------------------
// Comparisons: every pair of groups appears once. The user picks which
// pairs to run and can swap the direction (A vs B or B vs A).
// ---------------------------------------------------------------
const comparisonState = reactive({}); // key -> { selected, reversed }

function pairKey(a, b) {
    return [a, b].sort().join('|||');
}

const groupNames = computed(() =>
    groups.value.map(g => g.name.trim()).filter(n => n.length > 0)
);

// Create a default state (selected, default direction) for every new pair.
// Runs before rendering, so the list below always finds a state.
watch(groupNames, (names) => {
    const unique = [...new Set(names)];
    for (let i = 0; i < unique.length; i++) {
        for (let j = i + 1; j < unique.length; j++) {
            const key = pairKey(unique[i], unique[j]);
            if (!comparisonState[key]) {
                comparisonState[key] = { selected: true, reversed: false };
            }
        }
    }
}, { immediate: true });

const comparisonList = computed(() => {
    const names = [...new Set(groupNames.value)];
    const list = [];
    for (let i = 0; i < names.length; i++) {
        for (let j = i + 1; j < names.length; j++) {
            const key = pairKey(names[i], names[j]);
            const state = comparisonState[key];
            if (!state) continue;
            // Default: later group vs first group (first group = reference/control)
            const [group1, group2] = state.reversed ? [names[i], names[j]] : [names[j], names[i]];
            list.push({ key, group1, group2, state });
        }
    }
    return list;
});

const selectedComparisons = computed(() =>
    comparisonList.value.filter(c => c.state.selected)
);

function setAllComparisons(value) {
    comparisonList.value.forEach(c => { c.state.selected = value; });
}

// ---------------------------------------------------------------
// Start
// ---------------------------------------------------------------
const NAME_PATTERN = /^[A-Za-z0-9._-]+$/;

function startAnalysis() {
    // Validation: Check if any group is empty
    const hasEmptyGroups = groups.value.some(g => !g.name.trim() || !g.samples.trim());
    if (hasEmptyGroups) {
        $q.notify({ type: 'warning', message: 'Bitte füllen Sie alle Gruppennamen und Samples aus.' });
        return;
    }
    if (new Set(groupNames.value).size !== groupNames.value.length) {
        $q.notify({ type: 'warning', message: 'Jeder Gruppenname darf nur einmal vorkommen.' });
        return;
    }

    // Build the design matrix for any number of groups
    const designMatrix = {};
    for (const group of groups.value) {
        const samples = group.samples.split(',').map(s => s.trim()).filter(s => s.length > 0);
        const badName = [group.name.trim(), ...samples].find(n => !NAME_PATTERN.test(n));
        if (badName) {
            $q.notify({
                type: 'warning',
                message: `"${badName}" ist ungültig. Erlaubt sind Buchstaben, Zahlen, Punkt, Bindestrich und Unterstrich.`
            });
            return;
        }
        designMatrix[group.name.trim()] = samples;
    }

    const numberFields = {
        minCount: 'Minimale Counts',
        padjThreshold: 'adj. p-Wert',
        log2fcThreshold: 'log2 Fold Change',
        heatmapTopN: 'Gene in der Heatmap'
    };
    for (const [field, label] of Object.entries(numberFields)) {
        if (typeof options[field] !== 'number' || !Number.isFinite(options[field])) {
            $q.notify({ type: 'warning', message: `Bitte geben Sie einen Wert für „${label}“ ein.` });
            return;
        }
    }

    if (selectedComparisons.value.length === 0) {
        $q.notify({ type: 'warning', message: 'Bitte wählen Sie mindestens einen Vergleich aus.' });
        return;
    }

    const analysisOptions = {
        ...options,
        comparisons: selectedComparisons.value.map(c => ({ group1: c.group1, group2: c.group2 }))
    };

    analysisStore.startAnalysis(designMatrix, analysisOptions)
        .then(() => {
            $q.notify({ type: 'positive', message: 'Analyse gestartet!' });
            router.push('/');
        })
        .catch((error) => {
            // The backend explains invalid input in the response body
            const detail = typeof error?.response?.data === 'string' ? error.response.data : '';
            $q.notify({ type: 'negative', message: detail || 'Fehler beim Starten der Analyse.' });
        });
}

function handleFileSelection(file) {
    if (!file) return;

    analysisStore.uploadFile(file)
        .then(() => {
            $q.notify({ type: 'positive', message: 'Upload abgeschlossen!' });
        })
        .catch(() => {
            $q.notify({ type: 'negative', message: 'Upload fehlgeschlagen.' });
            countFile.value = null; // Reset the input if it fails
        });
}


// Computed property checking the store state
const isReadyToStart = computed(() => {
    return analysisStore.uploadedFileId !== null && !analysisStore.isAnalyzing;
});
</script>

<template>
    <div padding class="bg-white text-black">
        <div class="row justify-center">
            <q-card class="col-12 col-md-8 shadow-3">

                <q-card-section>
                    <div class="text-h6">1. Upload Count Data</div>

                    <q-file
                        v-model="countFile"
                        label="Count Matrix (.csv, .txt)"
                        outlined
                        accept=".txt, .csv, .tsv"
                        class="q-mt-sm"
                        @update:model-value="handleFileSelection"
                        :disable="analysisStore.isUploading || analysisStore.isAnalyzing"
                    >
                        <template v-slot:prepend><q-icon name="cloud_upload" /></template>

                        <template v-slot:append v-if="analysisStore.uploadedFileId">
                            <q-icon name="check_circle" color="positive" />
                        </template>
                    </q-file>

                    <div v-if="analysisStore.isUploading" class="q-mt-md">
                        <div class="text-caption">Uploading... {{ analysisStore.uploadProgress }}%</div>
                        <q-linear-progress :value="analysisStore.uploadProgress / 100" color="primary" class="q-mt-xs" />
                    </div>
                </q-card-section>

                <q-separator />

                <q-card-section>
                    <div class="row justify-between items-center q-mb-md">
                        <div class="text-h6">2. Experimental Design</div>
                        <q-btn color="secondary" icon="add" label="Gruppe hinzufügen" outline @click="addGroup" />
                    </div>

                    <div class="row q-col-gutter-md q-mt-sm">
                        <div class="col-12" v-for="(group, index) in groups" :key="index">
                            <q-card bordered flat class="bg-grey-1">
                                <q-card-section class="row items-center q-pb-none">
                                    <div class="text-subtitle1 text-weight-bold">Gruppe {{ index + 1 }}</div>
                                    <q-space />
                                    <q-btn v-if="groups.length > 2" icon="delete" color="negative" flat round dense @click="removeGroup(index)" />
                                </q-card-section>

                                <q-card-section class="row q-col-gutter-md">
                                    <div class="col-12 col-md-4">
                                        <q-input outlined v-model="group.name" label="Gruppenname (z.B. Ser_p38)" bg-color="white" />
                                    </div>
                                    <div class="col-12 col-md-8">
                                        <q-input outlined v-model="group.samples" label="Samples (kommagetrennt)" bg-color="white" />
                                    </div>
                                </q-card-section>
                            </q-card>
                        </div>
                    </div>
                </q-card-section>

                <q-separator />

                <q-card-section>
                    <div class="row justify-between items-center q-mb-sm">
                        <div class="text-h6">3. Vergleiche</div>
                        <div v-if="comparisonList.length > 1">
                            <q-btn flat dense no-caps color="primary" label="Alle" @click="setAllComparisons(true)" />
                            <q-btn flat dense no-caps color="primary" label="Keine" @click="setAllComparisons(false)" />
                        </div>
                    </div>
                    <div class="text-caption text-grey-8 q-mb-sm">
                        „A vs B“ bedeutet: ein positiver log2 Fold Change ist in A höher als in B.
                        Mit <q-icon name="swap_horiz" /> drehen Sie die Richtung um.
                    </div>

                    <div v-if="comparisonList.length === 0" class="text-grey-7">
                        Geben Sie mindestens zwei Gruppennamen ein.
                    </div>

                    <q-list bordered separator v-else>
                        <q-item v-for="c in comparisonList" :key="c.key" tag="label">
                            <q-item-section avatar>
                                <q-checkbox v-model="c.state.selected" />
                            </q-item-section>
                            <q-item-section>
                                <q-item-label>
                                    <span class="text-weight-bold">{{ c.group1 }}</span>
                                    vs
                                    <span class="text-weight-bold">{{ c.group2 }}</span>
                                </q-item-label>
                            </q-item-section>
                            <q-item-section side>
                                <q-btn flat round dense icon="swap_horiz" @click.prevent="c.state.reversed = !c.state.reversed">
                                    <q-tooltip>Richtung umdrehen</q-tooltip>
                                </q-btn>
                            </q-item-section>
                        </q-item>
                    </q-list>
                </q-card-section>

                <q-separator />

                <q-card-section>
                    <div class="row justify-between items-center q-mb-md">
                        <div class="text-h6">4. Analyse-Optionen</div>
                        <q-btn flat dense no-caps color="primary" icon="restart_alt" label="Standardwerte" @click="resetOptions" />
                    </div>

                    <div class="row q-col-gutter-md">
                        <div class="col-12 col-md-6">
                            <q-select outlined v-model="options.organism" :options="organismOptions"
                                      emit-value map-options label="Organismus (für Gen-Symbole)" />
                        </div>
                        <div class="col-12 col-md-6">
                            <q-input outlined type="number" v-model.number="options.minCount" label="Minimale Counts pro Gen"
                                     hint="Gene mit weniger Counts (Summe aller Samples) werden entfernt" :min="0" />
                        </div>
                        <div class="col-12 col-md-6">
                            <q-input outlined type="number" v-model.number="options.padjThreshold" label="Schwellenwert adj. p-Wert (FDR)"
                                     hint="Üblich: 0.05 oder 0.01" step="0.01" :min="0" :max="1"
                                     :rules="[v => (v > 0 && v <= 1) || 'Wert zwischen 0 und 1']" />
                        </div>
                        <div class="col-12 col-md-6">
                            <q-input outlined type="number" v-model.number="options.log2fcThreshold" label="Schwellenwert |log2 Fold Change|"
                                     hint="1 = mindestens doppelte bzw. halbe Expression" step="0.1" :min="0"
                                     :rules="[v => (v >= 0 && v <= 20) || 'Wert zwischen 0 und 20']" />
                        </div>
                        <div class="col-12 col-md-6">
                            <q-input outlined type="number" v-model.number="options.heatmapTopN" label="Gene in der Heatmap"
                                     hint="Die signifikantesten Gene nach adj. p-Wert" :min="2" :max="500"
                                     :rules="[v => (v >= 2 && v <= 500) || 'Wert zwischen 2 und 500']" />
                        </div>
                        <div class="col-12 col-md-6">
                            <q-select outlined v-model="options.heatmapScaling" :options="scalingOptions"
                                      emit-value map-options label="Heatmap-Skalierung" />
                        </div>
                    </div>

                    <div class="q-mt-xl text-center">
                        <q-btn
                            color="primary" icon="science" label="DESeq2 Analyse Starten"
                            @click="startAnalysis" :loading="analysisStore.isAnalyzing"
                            :disable="!isReadyToStart" size="lg"
                        />
                    </div>
                </q-card-section>
            </q-card>
        </div>
    </div>
</template>
